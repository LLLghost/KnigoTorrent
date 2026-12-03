package ru.knigotor;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import ru.knigotor.core.Inpx;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class BackgroundRatings {
    static final int PERIODIC_JOB_ID = 0x52415445;
    static final int IMMEDIATE_JOB_ID = 0x52415446;
    static final int BATCH_SIZE = 12;
    private static final int PRIORITY_LIMIT = BATCH_SIZE / 2;
    private static final long INTERVAL = TimeUnit.MINUTES.toMillis(15);
    private static final long EXHAUSTED_RECHECK = TimeUnit.DAYS.toMillis(1);
    private static final String TAG = "BackgroundRatings";
    private static final String LAST_SOURCE = "last-source";
    private static final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
    private static volatile Priority priority;

    private BackgroundRatings() {}

    static final class Settings {
        final boolean enabled;
        final boolean wifiOnly;
        final boolean requiresCharging;

        Settings(boolean enabled, boolean wifiOnly, boolean requiresCharging) {
            this.enabled = enabled;
            this.wifiOnly = wifiOnly;
            this.requiresCharging = requiresCharging;
        }

        boolean sameAs(Settings other) {
            return enabled == other.enabled && wifiOnly == other.wifiOnly
                    && requiresCharging == other.requiresCharging;
        }
    }

    static Settings settings(Context context) {
        SharedPreferences values = preferences(context);
        return new Settings(values.getBoolean("enabled", false), values.getBoolean("wifi-only", false),
                values.getBoolean("requires-charging", false));
    }

    static synchronized void configure(Context context, boolean enabled, boolean wifiOnly, boolean requiresCharging) {
        Settings updated = new Settings(enabled, wifiOnly, requiresCharging);
        boolean changed = !updated.sameAs(settings(context));
        preferences(context).edit().putBoolean("enabled", enabled).putBoolean("wifi-only", wifiOnly)
                .putBoolean("requires-charging", requiresCharging).apply();
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        if (changed || !enabled) {
            scheduler.cancel(PERIODIC_JOB_ID);
            scheduler.cancel(IMMEDIATE_JOB_ID);
        }
        if (!enabled) return;
        ensureScheduled(context, scheduler, updated);
        if (changed) schedule(scheduler, job(context, IMMEDIATE_JOB_ID, updated));
    }

    static synchronized void reconcile(Context context) {
        Settings current = settings(context);
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler != null && current.enabled) ensureScheduled(context, scheduler, current);
    }

    private static void ensureScheduled(Context context, JobScheduler scheduler, Settings current) {
        if (scheduler.getPendingJob(PERIODIC_JOB_ID) == null) {
            schedule(scheduler, job(context, PERIODIC_JOB_ID, current));
        }
    }

    private static JobInfo job(Context context, int id, Settings current) {
        JobInfo.Builder builder = new JobInfo.Builder(id, new ComponentName(context, RatingsJobService.class))
                .setPersisted(true)
                .setRequiresCharging(current.requiresCharging);
        if (current.wifiOnly && Build.VERSION.SDK_INT >= 28) {
            builder.setRequiredNetwork(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build());
        } else {
            // Android 8 cannot constrain a job to Wi-Fi. The service still checks its connection.
            builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        }
        if (id == PERIODIC_JOB_ID) builder.setPeriodic(INTERVAL);
        return builder.build();
    }

    private static void schedule(JobScheduler scheduler, JobInfo job) {
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
            Log.w(TAG, "Android did not schedule rating updates");
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("ratings-background", Context.MODE_PRIVATE);
    }

    static void prioritize(Context context, CatalogSearch.Query query, String scopedSourceKey) {
        boolean filtered = query != null && (!empty(query.text) || !empty(query.author) || !empty(query.language)
                || !empty(query.genre) || !query.excluded.isEmpty() || query.media != 0);
        priority = filtered ? new Priority(query, scopedSourceKey) : null;
    }

    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }

    static void addListener(Runnable listener) {
        listeners.add(listener);
    }

    static void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private static void scoresChanged() {
        if (listeners.isEmpty()) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            for (Runnable listener : listeners) listener.run();
        });
    }

    // The supplied connection belongs to this job's network, independent of the app's default route.
    static void runBatch(Context context, RatingsProvider.Connection connection, BooleanSupplier allowed) {
        if (!allowed.getAsBoolean() || Thread.currentThread().isInterrupted()) return;
        List<CatalogSearch.Source> sources = indexedSources(context);
        if (sources.isEmpty()) return;
        Batch batch = new Batch(BookDetailsStore.get(context), connection, allowed);
        try {
            batch.checkCurrentSearch(sources, priority);
            batch.checkCatalog(sources, preferences(context));
        } finally {
            if (batch.changed) scoresChanged();
        }
    }

    private static List<CatalogSearch.Source> indexedSources(Context context) {
        Map<String, CatalogSearch.Source> indexed = new LinkedHashMap<>();
        for (SourceRegistry.Source source : SourceRegistry.get(context).all()) {
            if (source.opds() || Thread.currentThread().isInterrupted()) continue;
            String key = CatalogStores.indexedKey(context, source);
            if (key == null || indexed.containsKey(key)) continue;
            try {
                CatalogDb catalog = CatalogStores.open(context, key);
                if (catalog.count(key) > 0) indexed.put(key, new CatalogSearch.Source(source.id, key, catalog));
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not read rating source", error);
            }
        }
        return new ArrayList<>(indexed.values());
    }

    private static final class Priority {
        final CatalogSearch.Query query;
        final String scope;

        Priority(CatalogSearch.Query query, String scope) {
            this.query = query;
            this.scope = scope;
        }
    }

    private static final class Batch {
        final BookDetailsStore details;
        final RatingsProvider.Connection connection;
        final BooleanSupplier allowed;
        int attempted;
        boolean changed;

        Batch(BookDetailsStore details, RatingsProvider.Connection connection, BooleanSupplier allowed) {
            this.details = details;
            this.connection = connection;
            this.allowed = allowed;
        }

        private boolean available() {
            return !Thread.currentThread().isInterrupted() && allowed.getAsBoolean();
        }

        private void checkCurrentSearch(List<CatalogSearch.Source> sources, Priority focus) {
            if (focus == null || !available()) return;
            CatalogSearch.Query query = focus.query;
            Map<CatalogSearch.Source, List<Inpx.Book>> matches = new LinkedHashMap<>();
            for (CatalogSearch.Source source : sources) {
                if (!available()) return;
                if (focus.scope != null && !focus.scope.equals(source.sourceKey)) continue;
                try {
                    List<Inpx.Book> books = source.database.unrated(source.sourceKey, query.text, query.author,
                            query.language, query.genre, query.excluded, query.media, PRIORITY_LIMIT);
                    if (!books.isEmpty()) matches.put(source, books);
                } catch (RuntimeException error) {
                    Log.w(TAG, "Could not prioritize rating source", error);
                }
            }
            for (int row = 0; row < PRIORITY_LIMIT; row++) {
                for (Map.Entry<CatalogSearch.Source, List<Inpx.Book>> entry : matches.entrySet()) {
                    if (attempted >= PRIORITY_LIMIT || !available()) return;
                    if (row >= entry.getValue().size()) continue;
                    try {
                        check(entry.getKey(), entry.getValue().get(row));
                    } catch (IOException ignored) {
                        // Unavailable providers do not leave a negative cache entry.
                    } catch (RuntimeException error) {
                        Log.w(TAG, "Could not save priority rating", error);
                    }
                }
            }
        }

        private void checkCatalog(List<CatalogSearch.Source> sources, SharedPreferences progress) {
            String last = progress.getString(LAST_SOURCE, "");
            int start = 0;
            for (int index = 0; index < sources.size(); index++) {
                if (sources.get(index).sourceKey.equals(last)) start = (index + 1) % sources.size();
            }
            Deque<Crawl> remaining = new ArrayDeque<>();
            for (int index = 0; index < sources.size(); index++) {
                remaining.addLast(new Crawl(sources.get((start + index) % sources.size()), progress));
            }
            while (attempted < BATCH_SIZE && available() && !remaining.isEmpty()) {
                Crawl crawl = remaining.removeFirst();
                try {
                    CatalogDb.RankedRow candidate = crawl.next();
                    if (candidate == null) continue;
                    progress.edit().putString(LAST_SOURCE, crawl.source.sourceKey).apply();
                    try {
                        check(crawl.source, candidate.book);
                        if (!available()) return;
                        crawl.advance(candidate.rowId);
                    } catch (IOException unavailable) {
                        if (!available()) return;
                        if (!crawl.retryLater(candidate.rowId)) continue;
                    }
                    remaining.addLast(crawl);
                } catch (RuntimeException error) {
                    Log.w(TAG, "Could not update rating source", error);
                }
            }
        }

        private void check(CatalogSearch.Source source, Inpx.Book book) throws IOException {
            if (!available()) return;
            attempted++;
            CatalogDb.Rating previous = source.database.rating(source.sourceKey, book);
            CatalogDb.Rating result = BookRatings.fetch(details, source.sourceKey, book, connection);
            if (!available() || source.database.saveRating(source.sourceKey, result) == 0) return;
            Double oldScore = previous == null ? null : previous.score;
            changed |= !Objects.equals(oldScore, result.score)
                    || (result.score != null && previous != null && previous.votes != result.votes);
        }
    }

    private static final class Crawl {
        final CatalogSearch.Source source;
        final SharedPreferences progress;
        final String positionKey;
        final String retryKey;
        final String nextSweepKey;
        final Deque<CatalogDb.RankedRow> rows = new ArrayDeque<>();
        long afterId;
        boolean wrapped;

        Crawl(CatalogSearch.Source source, SharedPreferences progress) {
            this.source = source;
            this.progress = progress;
            positionKey = "position." + source.sourceKey;
            retryKey = "retry." + source.sourceKey;
            nextSweepKey = "sweep." + source.sourceKey;
            afterId = progress.getLong(positionKey, 0);
        }

        CatalogDb.RankedRow next() {
            long now = System.currentTimeMillis();
            if (progress.getLong(nextSweepKey, 0) > now) return null;
            if (rows.isEmpty()) {
                rows.addAll(source.database.ratingCandidates(source.sourceKey, afterId, BATCH_SIZE));
                if (rows.isEmpty() && afterId != 0 && !wrapped) {
                    wrapped = true;
                    afterId = 0;
                    rows.addAll(source.database.ratingCandidates(source.sourceKey, afterId, BATCH_SIZE));
                }
                if (rows.isEmpty()) {
                    progress.edit().putLong(positionKey, 0).remove(retryKey)
                            .putLong(nextSweepKey, now + EXHAUSTED_RECHECK).apply();
                }
            }
            return rows.pollFirst();
        }

        void advance(long rowId) {
            afterId = rowId;
            progress.edit().putLong(positionKey, rowId).remove(retryKey).apply();
        }

        boolean retryLater(long rowId) {
            if (progress.getLong(retryKey, 0) != rowId) {
                progress.edit().putLong(retryKey, rowId).apply();
                return false;
            }
            // Keep a single retry on the next job, then let other records progress.
            advance(rowId);
            return true;
        }
    }
}
