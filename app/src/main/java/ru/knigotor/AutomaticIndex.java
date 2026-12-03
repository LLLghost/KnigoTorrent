package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.MagnetMetadata;
import ru.knigotor.core.TorrentCollectionImport;
import ru.knigotor.core.TorrentMeta;
import ru.knigotor.core.TorrentRanges;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.UUID;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

final class AutomaticIndex {
    private static final long MAX_INDEX_BYTES = 256L * 1024 * 1024;
    private static final int MAX_INDEX_TRIES = 3;
    private static final int MAX_MAGNET_TRIES = 2;
    private static final int MAX_NETWORK_JOBS = 3;
    private static final int MAGNET_TIMEOUT_SECONDS = 35;
    private static final long FIRST_BYTE_NANOS = TimeUnit.SECONDS.toNanos(55);
    private static final long NO_PROGRESS_NANOS = TimeUnit.SECONDS.toNanos(40);
    private enum Phrase {
        PAUSED(R.string.index_paused),
        QUEUED(R.string.index_queued),
        QUEUED_VERIFY(R.string.index_queued_verify),
        QUEUED_DOWNLOAD(R.string.index_queued_download),
        CHECKING(R.string.index_checking),
        CONNECTING(R.string.index_connecting),
        METADATA_ERROR(R.string.index_metadata_error),
        SOURCE_DISABLED(R.string.index_source_disabled),
        NEED_SOURCE(R.string.index_need_source),
        GET_MAGNET(R.string.index_get_magnet),
        MISSING_MAGNETS(R.string.index_missing_magnets),
        DIRECT_ONLY(R.string.index_direct_only),
        MISSING_INPX(R.string.index_missing_inpx),
        ISO_CONTENTS(R.string.index_iso_contents),
        INDEX(R.string.index_label),
        CACHED_INDEX(R.string.index_cached),
        BAD_INDEX_SIZE(R.string.index_bad_size),
        NO_CACHED_PIECES(R.string.index_no_cached_pieces),
        BAD_LOCAL_INPX(R.string.index_bad_local),
        INDEXING(R.string.index_running),
        NEED_V1(R.string.index_need_v1),
        MAGNET_MISMATCH(R.string.index_magnet_mismatch),
        NO_PROGRESS(R.string.index_no_progress),
        STOPPED(R.string.index_stopped),
        NO_PEERS(R.string.index_no_peers),
        UNAVAILABLE(R.string.index_unavailable);

        final int resource;

        Phrase(int resource) { this.resource = resource; }
        String text() { return UiLanguage.text(resource); }

        static Phrase read(JSONObject record) {
            String code = record.optString("messageCode", "");
            if (!code.isEmpty()) {
                try { return Phrase.valueOf(code); }
                catch (IllegalArgumentException unknown) { return UNAVAILABLE; }
            }
            // Before localization, the queue saved rendered Russian messages. Do not
            // persist arbitrary library or network text in new records.
            if (record.isNull("message")) return null;
            switch (record.optString("message")) {
                case "Индексация приостановлена.": return PAUSED;
                case "В очереди на индексацию…": return QUEUED;
                case "В очереди на проверку…": return QUEUED_VERIFY;
                case "В очереди на загрузку…": return QUEUED_DOWNLOAD;
                case "Проверяю сохранённые данные…": return CHECKING;
                case "Подключаюсь к раздаче…": return CONNECTING;
                case "Не удалось открыть метаданные или индекс.": return METADATA_ERROR;
                case "Источник отключён.": return SOURCE_DISABLED;
                case "Для индекса нужен файл раздачи или magnet.": return NEED_SOURCE;
                case "Получаю метаданные magnet…": return GET_MAGNET;
                case "Некоторые дополнения magnet ещё недоступны.": return MISSING_MAGNETS;
                case "Доступны отдельные файлы. Для остальных книг нужен INPX.": return DIRECT_ONLY;
                case "В раздаче не найден индекс INPX.": return MISSING_INPX;
                case "Оглавление ISO": return ISO_CONTENTS;
                case "Индекс": return INDEX;
                case "Читаю индекс из кэша": return CACHED_INDEX;
                case "Недопустимый размер INPX.": return BAD_INDEX_SIZE;
                case "Сохранённые куски индекса недоступны.": return NO_CACHED_PIECES;
                case "Локальный INPX отсутствует или превышает лимит.": return BAD_LOCAL_INPX;
                case "Индексирую книги для поиска…": return INDEXING;
                case "Для этой ссылки нужны метаданные BitTorrent v1.": return NEED_V1;
                case "Полученные метаданные не совпадают с magnet-ссылкой.": return MAGNET_MISMATCH;
                case "Пиры не передают нужные части индекса.": return NO_PROGRESS;
                case "Индексация остановлена.": return STOPPED;
                case "Пиры для индекса пока недоступны.": return NO_PEERS;
                case "Индекс пока недоступен.": return UNAVAILABLE;
                case "": return null;
                default: return UNAVAILABLE;
            }
        }
    }
    private static AutomaticIndex instance;

    static synchronized AutomaticIndex get(Context context) {
        if (instance == null) instance = new AutomaticIndex(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final SourceRegistry registry;
    private final SharedPreferences state;
    private final File metainfo;
    private final File oldIndexCache;
    private final File sourceCaches;
    private final File stagedIndices;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Runnable> listeners = new CopyOnWriteArraySet<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
            action -> daemon(action, "knigotor-index-local"));
    private final ExecutorService networkWorkers = Executors.newFixedThreadPool(MAX_NETWORK_JOBS,
            action -> daemon(action, "knigotor-index-network"));
    private final Map<String, Active> active = new HashMap<>();

    private static final long MAX_INTAKE_MILLIS = 90_000;
    private final Set<Context> visibleActivities = Collections.newSetFromMap(new IdentityHashMap<>());
    private IndexingService foreground;
    private boolean startRequested;
    private boolean servicePaused;
    private int intakes;
    private long intakeUntil;
    private ScheduledFuture<?> wake;
    private boolean preparing;
    private boolean notificationPending;

    private AutomaticIndex(Context context) {
        this.context = context;
        registry = SourceRegistry.get(context);
        state = context.getSharedPreferences("automatic-index-v1", Context.MODE_PRIVATE);
        metainfo = new File(context.getFilesDir(), "torrent");
        oldIndexCache = new File(context.getCacheDir(), "index-pieces");
        sourceCaches = new File(context.getCacheDir(), "index-pieces-by-source");
        stagedIndices = new File(context.getFilesDir(), "queued-indices");
    }

    private static Thread daemon(Runnable action, String name) {
        Thread thread = new Thread(action, name);
        thread.setDaemon(true);
        return thread;
    }

    synchronized void activityStarted(Context activity) {
        if (visibleActivities.isEmpty()) servicePaused = false;
        visibleActivities.add(activity);
        requestForeground();
    }

    synchronized void activityStopped(Context activity) {
        visibleActivities.remove(activity);
    }

    synchronized void beginIntake() {
        servicePaused = false;
        intakes++;
        intakeUntil = SystemClock.elapsedRealtime() + MAX_INTAKE_MILLIS;
        requestForeground();
    }

    synchronized void endIntake() {
        if (intakes > 0) intakes--;
        sendUpdate();
    }

    private boolean intakePending() {
        return intakes > 0 && SystemClock.elapsedRealtime() < intakeUntil;
    }

    private void requestForeground() {
        if (foreground != null || startRequested || servicePaused || visibleActivities.isEmpty()
                || (!intakePending() && nextDue() == Long.MAX_VALUE)) return;
        startRequested = IndexingService.requestStart(context);
    }

    synchronized void serviceStartFailed() {
        startRequested = false;
        sendUpdate();
    }

    synchronized boolean serviceStarted(IndexingService service) {
        startRequested = false;
        foreground = service;
        boolean hasWork = hasForegroundWork();
        if (hasWork) schedule();
        else foreground = null;
        return hasWork;
    }

    synchronized boolean serviceIdle(IndexingService service) {
        if (foreground != service || hasForegroundWork()) return false;
        foreground = null;
        schedule();
        return true;
    }

    synchronized void pauseService(IndexingService service) {
        if (foreground == service) servicePaused = true;
        serviceStopped(service);
    }

    synchronized void serviceStopped(IndexingService service) {
        if (foreground != service) return;
        foreground = null;
        startRequested = false;
        intakes = 0;
        // No retry is consumed: unfinished jobs keep their due time and cached pieces.
        // Keep worker slots until unwinding so a later service cannot duplicate active work.
        active.values().removeIf(task -> {
            if (task.thread == null) return true;
            task.suspended = true;
            task.thread.interrupt();
            return false;
        });
        schedule();
        sendUpdate();
    }

    private boolean hasForegroundWork() {
        return intakePending() || !active.isEmpty() || preparing || nextDue() != Long.MAX_VALUE;
    }

    synchronized boolean keepCpuAwake(IndexingService service) {
        if (foreground != service) return false;
        if (intakePending() || preparing || nextDue() <= System.currentTimeMillis()) return true;
        for (Active task : active.values()) {
            if (!task.suspended && current(task.job)) return true;
        }
        return false;
    }

    synchronized String foregroundStatus() {
        for (Active task : active.values()) {
            if (!task.suspended && current(task.job)) return task.phase.get();
        }
        Job next = null;
        for (Job job : pending(Long.MAX_VALUE)) {
            if (next == null || job.due < next.due) next = job;
        }
        if (next == null) return UiLanguage.text(R.string.index_service_preparing);
        String detail = status(next.id);
        return detail == null ? Phrase.QUEUED.text() : detail;
    }

    synchronized void resume() {
        for (SourceRegistry.Source source : registry.all()) {
            if (!source.opds()) queue(source, false);
        }
        requestForeground();
        schedule();
        sendUpdate();
    }

    synchronized void enqueue(List<SourceRegistry.Source> sources) {
        for (SourceRegistry.Source source : sources) {
            if (!source.opds()) queue(source, false);
        }
        requestForeground();
        schedule();
        sendUpdate();
    }

    void retry(SourceRegistry.Source source) {
        retryAll(Collections.singletonList(source));
    }

    synchronized void retryAll(List<SourceRegistry.Source> sources) {
        servicePaused = false;
        for (SourceRegistry.Source source : sources) {
            Active task = active.get(source.id);
            if (!source.opds() && (task == null || !current(task.job))) queue(source, true);
        }
        requestForeground();
        schedule();
        sendUpdate();
    }

    void enqueueLocalIndex(SourceRegistry.Source source, File input) throws IOException {
        if (!input.isFile() || input.length() <= 0 || input.length() > MAX_INDEX_BYTES) {
            throw new IndexFailure(Phrase.BAD_LOCAL_INPX);
        }
        Files.createDirectories(stagedIndices.toPath());
        String name = UUID.randomUUID().toString();
        String selection = "local:" + name;
        File output = selectionFile(selection);
        try {
            Files.copy(input.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
            try (RandomAccessFile persisted = new RandomAccessFile(output, "rw")) {
                persisted.getFD().sync();
            }
            enqueueSelectedIndex(source, selection);
        } catch (IOException | RuntimeException failure) {
            output.delete();
            throw failure;
        }
    }

    void enqueueTorrentIndex(SourceRegistry.Source source, String token) throws IOException {
        if (token == null || token.isEmpty()) throw new IndexFailure(Phrase.MISSING_INPX);
        enqueueSelectedIndex(source, "torrent:" + token);
    }

    private synchronized void enqueueSelectedIndex(SourceRegistry.Source source, String selection)
            throws IOException {
        SourceRegistry.Source current = registry.find(source.id);
        if (current == null || current.opds()) throw new IndexFailure(Phrase.SOURCE_DISABLED);
        Job old = load(source.id);
        Job queued = Job.ready(source.id, old, fingerprint(current)).withSelection(selection);
        String oldRecord = state.getString(source.id, null);
        if (!state.edit().putString(source.id, payload(queued)).commit()) {
            // SharedPreferences also updates its in-process view when disk IO fails.
            // Restore that view before the caller deletes its unaccepted staged file.
            SharedPreferences.Editor restore = state.edit();
            if (oldRecord == null) restore.remove(source.id);
            else restore.putString(source.id, oldRecord);
            restore.apply();
            throw new IndexFailure(Phrase.UNAVAILABLE);
        }
        stopActive(source.id);
        if (old != null && !old.selection.equals(selection)) deleteSelection(old.selection);
        requestForeground();
        schedule();
        sendUpdate();
    }

    // Only a local name generated by enqueueLocalIndex can resolve to an on-disk path.
    private File selectionFile(String selection) {
        if (!selection.matches("local:[a-f0-9-]{36}")) return null;
        return new File(stagedIndices, selection.substring("local:".length()) + ".inpx");
    }

    private void deleteSelection(String selection) {
        File old = selectionFile(selection);
        if (old != null) old.delete();
    }

    private void queue(SourceRegistry.Source source, boolean forced) {
        Job old = load(source.id);
        String signature = fingerprint(source);
        if (old != null && !forced) {
            if (signature.equals(old.signature)) return;
            if (old.signature.isEmpty() && (old.failures == 0 || old.due != Long.MAX_VALUE
                    || old.message == Phrase.PAUSED)) {
                long due = old.due;
                if (old.failures > 0 && due != Long.MAX_VALUE) {
                    due = Math.min(due, nextRetry(old.failures));
                }
                save(new Job(old.id, old.generation, old.failures, due, old.message, old.origin, signature)
                        .withSelection(old.selection));
                return;
            }
        }
        save(Job.ready(source.id, old, signature));
        stopActive(source.id);
    }

    synchronized void cancel(String sourceId) {
        Job job = load(sourceId);
        if (job == null) return;
        boolean removed = registry.find(sourceId) == null;
        save(new Job(sourceId, job.generation + 1, job.failures, Long.MAX_VALUE,
                Phrase.PAUSED, job.origin, job.signature).withSelection(removed ? "" : job.selection));
        if (removed) deleteSelection(job.selection);
        stopActive(sourceId);
        schedule();
        sendUpdate();
    }

    synchronized void markManual(String sourceId) {
        Job previous = load(sourceId);
        SourceRegistry.Source source = registry.find(sourceId);
        save(new Job(sourceId, previous == null ? 1 : previous.generation + 1, 0,
                Long.MAX_VALUE, null, "manual", source == null ? "" : fingerprint(source)));
        stopActive(sourceId);
        if (previous != null) deleteSelection(previous.selection);
        schedule();
        sendUpdate();
    }

    synchronized String status(String sourceId) {
        Active task = active.get(sourceId);
        if (task != null && !task.suspended && current(task.job)) return task.phase.get();
        Job job = load(sourceId);
        if (job == null) return null;
        if (servicePaused && job.due != Long.MAX_VALUE) return Phrase.PAUSED.text();
        if (job.message == null) return null;
        long remaining = job.due - System.currentTimeMillis();
        if (job.failures > 0 && job.due != Long.MAX_VALUE && remaining > 0) {
            long seconds = (remaining + 999) / 1000;
            String interval = seconds < 60 ? UiLanguage.text(R.string.index_seconds, seconds)
                    : UiLanguage.text(R.string.index_minutes, (seconds + 59) / 60);
            return UiLanguage.text(R.string.index_retry, job.message.text(), interval);
        }
        return job.message.text();
    }

    synchronized boolean processing(String sourceId) {
        if (servicePaused) return false;
        Active task = active.get(sourceId);
        if (task != null && current(task.job)) return true;
        Job job = load(sourceId);
        return job != null && job.due <= System.currentTimeMillis();
    }

    synchronized boolean active() {
        return !servicePaused && (preparing || !active.isEmpty() || nextDue() <= System.currentTimeMillis());
    }

    void addListener(Runnable listener) {
        listeners.add(listener);
    }

    void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private synchronized void sendUpdate() {
        if (notificationPending) return;
        notificationPending = true;
        main.post(() -> {
            synchronized (AutomaticIndex.this) {
                notificationPending = false;
            }
            for (Runnable listener : listeners) listener.run();
        });
    }

    private List<Job> pending(long due) {
        List<Job> jobs = new ArrayList<>();
        for (SourceRegistry.Source source : registry.all()) {
            Job job = load(source.id);
            if (job != null && job.due <= due && job.due != Long.MAX_VALUE && !active.containsKey(job.id)) jobs.add(job);
        }
        return jobs;
    }

    private long nextDue() {
        long due = Long.MAX_VALUE;
        for (Job job : pending(Long.MAX_VALUE)) due = Math.min(due, job.due);
        return due;
    }

    private void schedule() {
        if (wake != null) wake.cancel(false);
        wake = null;
        if (foreground == null || preparing) return;
        long due = nextDue();
        wake = due == Long.MAX_VALUE ? null
                : executor.schedule(this::drain, Math.max(0, due - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
    }

    private void drain() {
        List<Active> jobs = new ArrayList<>();
        synchronized (this) {
            if (foreground == null) return;
            preparing = true;
            wake = null;
            for (Job job : pending(System.currentTimeMillis())) {
                Active task = new Active(job);
                active.put(job.id, task);
                jobs.add(task);
            }
        }
        List<Active> network = new ArrayList<>();
        try {
            for (Active task : jobs) {
                if (attempt(task, Phrase.CHECKING, () -> prepare(task.job))) network.add(task);
            }
        } finally {
            synchronized (this) {
                preparing = false;
                for (Active task : network) networkWorkers.execute(() -> attempt(task, Phrase.CONNECTING, () -> {
                    prepareOnline(task.job);
                    return false;
                }));
                schedule();
                sendUpdate();
            }
        }
    }

    private interface Work { boolean run() throws IOException; }

    private boolean attempt(Active task, Phrase label, Work work) {
        Job job = task.job;
        synchronized (this) {
            if (active.get(job.id) != task) return false;
            if (foreground == null || task.suspended || !current(job) || registry.find(job.id) == null) {
                active.remove(job.id);
                schedule();
                return false;
            }
            task.thread = Thread.currentThread();
            task.phase = label::text;
            sendUpdate();
        }
        boolean needsNetwork = false;
        try {
            needsNetwork = work.run();
        } catch (InterruptedIOException cancelled) {
            // Cancellation changes the job generation. A socket timeout can still be retried.
            if (!Thread.currentThread().isInterrupted() && !task.suspended) fail(job, message(cancelled));
        } catch (IOException unavailable) {
            if (!task.suspended) fail(job, message(unavailable));
        } catch (RuntimeException | LinkageError failed) {
            if (!task.suspended) fail(job, Phrase.METADATA_ERROR);
        } finally {
            synchronized (this) {
                task.thread = null;
                Thread.interrupted();
                needsNetwork = needsNetwork && foreground != null && !task.suspended
                        && current(job) && registry.find(job.id) != null;
                if (needsNetwork) task.phase = Phrase.QUEUED_DOWNLOAD::text;
                else active.remove(job.id, task);
                schedule();
                sendUpdate();
            }
        }
        return needsNetwork;
    }

    private void stopActive(String sourceId) {
        Active task = active.get(sourceId);
        if (task == null) return;
        if (task.thread != null) task.thread.interrupt();
        else active.remove(sourceId);
    }

    private synchronized void update(Job job, Supplier<String> phase) {
        Active task = active.get(job.id);
        if (task == null || task.job.generation != job.generation) return;
        task.phase = phase;
        sendUpdate();
    }

    private boolean prepare(Job job) throws IOException {
        ensureCurrent(job);
        SourceRegistry.Source source = registry.find(job.id);
        if (source == null) throw new InterruptedIOException(Phrase.SOURCE_DISABLED.text());
        if (source.parts.isEmpty()) {
            if (source.magnets.isEmpty()) {
                complete(job, Phrase.NEED_SOURCE);
                return false;
            }
            // A pending magnet has no torrent paths until BEP 9 resolves.
            return true;
        }

        TorrentLibrary library = new TorrentLibrary(source, metainfo);
        String key = library.primary.meta.key;
        CatalogStores.recordKey(context, job.id, key);
        if (!job.selection.isEmpty()) {
            if (job.selection.startsWith("local:")) {
                File file = selectionFile(job.selection);
                if (file == null) throw new IndexFailure(Phrase.BAD_LOCAL_INPX);
                install(job, library, file, "manual");
                return false;
            }
            // A selected torrent member may be in an ISO; online preparation never
            // substitutes another INPX for the exact member the user chose.
            return true;
        }
        CatalogDb db = CatalogStores.open(context, key);
        long existing = db.count(key);
        Job saved = load(job.id);
        String origin = saved == null ? "" : saved.origin;
        boolean direct = origin.equals("direct");
        IOException localError = null;
        if (existing == 0 || !origin.equals("manual")) {
            for (String reference : source.localIndices) {
                if (!reference.matches("[a-f0-9]{64}")) continue;
                String localOrigin = "local:" + reference;
                if (existing > 0 && origin.equals(localOrigin)) break;
                File path = new File(metainfo, reference + ".inpx");
                try {
                    install(job, library, path, localOrigin);
                    return false;
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (IOException unusable) {
                    localError = unusable;
                }
            }
        }

        boolean directOnly = library.onlyDirectFiles();
        if (!library.directBooks().isEmpty() && (existing == 0
                || (direct && directOnly && library.directBooks().size() > existing))) {
            installDirect(job, library, library.directBooks());
            existing = library.directBooks().size();
            direct = true;
        }
        if (existing > 0 && (!direct || directOnly)) {
            complete(job, null);
            return false;
        }

        List<TorrentLibrary.Member> options = library.indices(null, false);
        for (TorrentLibrary.Member index : options) {
            if (cachedDirectory(job, index) == null) continue;
            try {
                downloadIndex(job, library, index, false);
                return false;
            } catch (InterruptedIOException cancelled) {
                throw cancelled;
            } catch (IOException unusable) {
                localError = unusable;
            }
        }
        if (localError != null && source.magnets.isEmpty() && !library.hasImages()
                && options.isEmpty() && existing == 0) {
            throw localError;
        }
        return true;
    }

    private void prepareOnline(Job job) throws IOException {
        SourceRegistry.Source source = registry.find(job.id);
        if (source == null) throw new InterruptedIOException(Phrase.SOURCE_DISABLED.text());
        if (job.selection.startsWith("torrent:") && !source.parts.isEmpty()) {
            installSelectedTorrentIndex(job, new TorrentLibrary(source, metainfo));
            return;
        }
        IOException failure = null;
        Set<String> triedIndices = new HashSet<>();
        Set<String> offlineSwarms = new HashSet<>();
        List<String> lastParts = Collections.emptyList();
        Set<String> triedMagnets = new HashSet<>();
        for (int round = 0; round <= MAX_MAGNET_TRIES; round++) {
            ensureCurrent(job);
            if (!source.parts.equals(lastParts)) {
                lastParts = source.parts;
                TorrentLibrary library = new TorrentLibrary(source, metainfo);
                try {
                    if (tryIndices(job, library, triedIndices, offlineSwarms)) return;
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (IOException unavailable) {
                    failure = unavailable;
                }
                try {
                    if (tryImages(job, library)) return;
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (IOException unavailable) {
                    failure = unavailable;
                }
            }
            String magnet = nextIndexMagnet(source, triedMagnets);
            if (magnet == null || round == MAX_MAGNET_TRIES) break;
            try {
                triedMagnets.add(magnet);
                update(job, Phrase.GET_MAGNET::text);
                source = resolveOne(source, magnet, MAGNET_TIMEOUT_SECONDS);
                recordSignature(job, source);
                if (!prepare(job)) return;
            } catch (InterruptedIOException cancelled) {
                throw cancelled;
            } catch (IOException unavailable) {
                failure = unavailable;
            }
        }
        if (failure != null) throw failure;
        if (nextIndexMagnet(source, triedMagnets) != null) throw new IndexFailure(Phrase.MISSING_MAGNETS);
        if (!source.parts.isEmpty() && load(job.id).origin.equals("direct")) {
            complete(job, Phrase.DIRECT_ONLY);
        } else {
            complete(job, Phrase.MISSING_INPX);
        }
    }

    private void installSelectedTorrentIndex(Job job, TorrentLibrary library) throws IOException {
        String token = job.selection.substring("torrent:".length());
        for (TorrentLibrary.Member index : library.indices(null, false)) {
            if (index.token().equals(token)) {
                downloadIndex(job, library, index, true);
                return;
            }
        }
        if (library.hasImages()) {
            File scratch = newScratch();
            try {
                TorrentLibrary.Ranges opener = part -> ranges(part, scratch, sourceCache(job), true,
                        new IdleBudget(job, Phrase.ISO_CONTENTS, 0));
                for (TorrentLibrary.Member index : library.indices(opener, true)) {
                    if (index.token().equals(token)) {
                        downloadIndex(job, library, index, true);
                        return;
                    }
                }
            } finally {
                deleteTree(scratch);
            }
        }
        throw new IndexFailure(Phrase.MISSING_INPX);
    }

    private static String nextIndexMagnet(SourceRegistry.Source source, Set<String> tried) {
        for (String magnet : source.magnets) {
            if (tried.contains(magnet)) continue;
            if (!source.parts.isEmpty()) {
                List<TorrentCollectionImport.Source> parsed = TorrentCollectionImport.parseMagnets(magnet, "", "");
                if (!parsed.isEmpty()) {
                    String name = basename(parsed.get(0).title);
                    // Known update archive links provide book payload, not a separate INPX.
                    if (name.matches("(?:fb2|usr)-[0-9]+-[0-9]+\\.(?:zip|rar)")) continue;
                }
            }
            return magnet;
        }
        return null;
    }

    private boolean tryIndices(Job job, TorrentLibrary library, Set<String> attempted, Set<String> offlineSwarms)
            throws IOException {
        List<TorrentLibrary.Member> options = library.indices(null, false);
        IOException failure = null;
        int tried = 0;
        for (TorrentLibrary.Member index : options) {
            if (tried >= MAX_INDEX_TRIES) break;
            String swarm = index.part.meta.key;
            if (offlineSwarms.contains(swarm) || !attempted.add(index.token())) continue;
            tried++;
            try {
                downloadIndex(job, library, index, true);
                return true;
            } catch (InterruptedIOException cancelled) {
                throw cancelled;
            } catch (NoPeers unavailable) {
                offlineSwarms.add(swarm);
                failure = unavailable;
            } catch (IOException unavailable) {
                failure = unavailable;
            }
        }
        if (failure != null) throw failure;
        return false;
    }

    private boolean tryImages(Job job, TorrentLibrary library) throws IOException {
        if (!library.hasImages()) return false;
        File scratch = newScratch();
        try {
            TorrentLibrary.Ranges opener = part -> ranges(part, scratch, sourceCache(job), true,
                    new IdleBudget(job, Phrase.ISO_CONTENTS, 0));
            IOException failure = null;
            int tried = 0;
            for (TorrentLibrary.Member index : library.indices(opener, true)) {
                if (index.inner == null || ++tried > MAX_INDEX_TRIES) continue;
                try {
                    downloadIndex(job, library, index, true);
                    return true;
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (IOException unavailable) {
                    failure = unavailable;
                }
            }
            List<Inpx.Book> direct = library.directBooks(opener);
            if (!direct.isEmpty()) {
                installDirect(job, library, direct);
                complete(job, null);
                return true;
            }
            if (failure != null) throw failure;
            return false;
        } finally {
            deleteTree(scratch);
        }
    }

    private void downloadIndex(Job job, TorrentLibrary library, TorrentLibrary.Member index, boolean network)
            throws IOException {
        if (index.size <= 0 || index.size > MAX_INDEX_BYTES) throw new IndexFailure(Phrase.BAD_INDEX_SIZE);
        ensureCurrent(job);
        File scratch = newScratch();
        try {
            File raw = new File(scratch, "catalog.inpx");
            File available = network ? sourceCache(job) : cachedDirectory(job, index);
            if (available == null) throw new IndexFailure(Phrase.NO_CACHED_PIECES);
            IdleBudget transfer = new IdleBudget(job, network ? Phrase.INDEX : Phrase.CACHED_INDEX, index.size);
            try (TorrentRanges ranges = ranges(index.part, scratch, available, network, transfer);
                 OutputStream output = transfer.track(new FileOutputStream(raw))) {
                index.copy(ranges, output);
            }
            install(job, library, raw, job.selection.isEmpty() ? "torrent:" + index.token() : "manual");
        } finally {
            deleteTree(scratch);
        }
    }

    private void install(Job job, TorrentLibrary library, File index, String origin) throws IOException {
        if (!index.isFile() || index.length() <= 0 || index.length() > MAX_INDEX_BYTES) {
            throw new IndexFailure(Phrase.BAD_LOCAL_INPX);
        }
        ensureCurrent(job);
        String key = library.primary.meta.key;
        update(job, Phrase.INDEXING::text);
        CatalogStores.open(context, key).replaceCatalog(key, index, library.directBooks());
        recordOrigin(job, origin);
        complete(job, null);
    }

    private void installDirect(Job job, TorrentLibrary library, List<Inpx.Book> books) throws IOException {
        ensureCurrent(job);
        String key = library.primary.meta.key;
        CatalogStores.open(context, key).replaceDirect(key, books);
        recordOrigin(job, "direct");
    }

    SourceRegistry.Source resolveForArchive(SourceRegistry.Source source, String archive) throws IOException {
        if (source == null || archive == null || archive.isEmpty() || source.magnets.isEmpty()) return source;
        String expected = basename(archive);
        for (String magnet : source.magnets) {
            List<TorrentCollectionImport.Source> parsed = TorrentCollectionImport.parseMagnets(magnet, "", "");
            if (!parsed.isEmpty() && expected.equals(basename(parsed.get(0).title))) {
                return resolveOne(source, magnet, MAGNET_TIMEOUT_SECONDS);
            }
        }
        return source;
    }

    private SourceRegistry.Source resolveOne(SourceRegistry.Source source, String magnet, int timeout) throws IOException {
        List<TorrentCollectionImport.Source> parsed = TorrentCollectionImport.parseMagnets(magnet, "", "");
        if (parsed.isEmpty() || !parsed.get(0).key.matches("[a-f0-9]{40}")) {
            throw new IndexFailure(Phrase.NEED_V1);
        }
        String hash = parsed.get(0).key;
        SourceRegistry.Source current = registry.find(source.id);
        if (current == null) throw new InterruptedIOException(Phrase.SOURCE_DISABLED.text());
        for (String part : current.parts) {
            if (TorrentMeta.load(new File(metainfo, part + ".torrent")).key.equals(hash)) {
                return registry.addResolved(current, magnet, part);
            }
        }
        File scratch = newScratch();
        try {
            File resolved = new File(scratch, "magnet.torrent");
            MagnetMetadata.resolve(magnet, resolved, timeout);
            List<TorrentCollectionImport.Source> saved = TorrentCollectionImport.discover(resolved, metainfo);
            if (saved.isEmpty() || saved.get(0).meta == null || !hash.equals(saved.get(0).meta.key)) {
                throw new IndexFailure(Phrase.MAGNET_MISMATCH);
            }
            return registry.addResolved(current, magnet, saved.get(0).reference);
        } finally {
            deleteTree(scratch);
        }
    }

    private File sourceCache(Job job) {
        // Source IDs are registry identifiers, never tracker URLs or user-supplied paths.
        return new File(sourceCaches, fingerprint(Collections.singletonList(job.id)));
    }

    private TorrentRanges ranges(TorrentLibrary.Part part, File scratch, File pieceCache, boolean network,
                                 IdleBudget progress)
            throws IOException {
        return new TorrentRanges(part.file, part.meta, pieceCache, new File(scratch, "engine"), progress,
                network, oldIndexCache);
    }

    private File cachedDirectory(Job job, TorrentLibrary.Member index) {
        File cache = sourceCache(job);
        if (TorrentRanges.isCached(cache, oldIndexCache, index.part.meta, index.outer)) return cache;
        File oldCache = new File(context.getCacheDir(), "pieces");
        return TorrentRanges.isCached(oldCache, index.part.meta, index.outer) ? oldCache : null;
    }

    private final class IdleBudget implements ru.knigotor.core.TorrentReader.Progress {
        final Job job;
        final Phrase label;
        final long total;
        long lastData = System.nanoTime();
        long lastStatus;
        long completed;
        long piece = -1;
        int received;
        int peers;
        boolean seenBytes;

        IdleBudget(Job job, Phrase label, long total) {
            this.job = job;
            this.label = label;
            this.total = total;
        }

        @Override public void update(long index, int bytes, int size, int peers) throws IOException {
            checkStillActive();
            this.peers = peers;
            long now = System.nanoTime();
            if (index != piece) {
                piece = index;
                received = 0;
            }
            if (bytes > received) {
                received = bytes;
                lastData = now;
                seenBytes = true;
            } else if (now - lastData >= (seenBytes ? NO_PROGRESS_NANOS : FIRST_BYTE_NANOS)) {
                if (peers == 0) throw new NoPeers();
                throw new IndexFailure(Phrase.NO_PROGRESS);
            }
            publish(now, bytes, size);
        }

        private void publish(long now, int bytes, int size) {
            if (lastStatus != 0 && now - lastStatus < TimeUnit.SECONDS.toNanos(2)) return;
            lastStatus = now;
            long finished = completed;
            int peerCount = peers;
            boolean findingPeers = !seenBytes && finished == 0;
            AutomaticIndex.this.update(job, () -> {
                String done = total > 0 && finished > 0
                        ? UiLanguage.text(R.string.index_transfer, amount(finished), amount(total))
                        : bytes > 0 && size > 0
                        ? UiLanguage.text(R.string.index_transfer_block, amount(bytes), amount(size)) : "";
                String network = peerCount > 0 ? UiLanguage.text(R.string.index_peers, peerCount)
                        : findingPeers ? UiLanguage.text(R.string.index_find_peers) : "";
                return label.text() + done + network;
            });
        }

        OutputStream track(OutputStream stream) {
            return new OutputStream() {
                @Override public void write(int value) throws IOException {
                    stream.write(value);
                    advance(1);
                }
                @Override public void write(byte[] bytes, int start, int count) throws IOException {
                    stream.write(bytes, start, count);
                    advance(count);
                }
                @Override public void close() throws IOException { stream.close(); }
            };
        }

        private void advance(int count) throws IOException {
            checkStillActive();
            completed += count;
            publish(System.nanoTime(), 0, 0);
        }

        private void checkStillActive() throws IOException {
            TorrentRanges.checkInterrupted();
            if (!current(job)) throw new InterruptedIOException(Phrase.STOPPED.text());
        }
    }

    private static class IndexFailure extends IOException {
        private static final long serialVersionUID = 1L;
        final Phrase phrase;

        IndexFailure(Phrase phrase) {
            super(phrase.text());
            this.phrase = phrase;
        }
    }

    private static final class NoPeers extends IndexFailure {
        private static final long serialVersionUID = 1L;

        NoPeers() { super(Phrase.NO_PEERS); }
    }

    private static String amount(long bytes) {
        return bytes >= 1024 * 1024 ? UiLanguage.text(R.string.index_mebibytes, bytes / 1048576.0)
                : UiLanguage.text(R.string.index_kibibytes, (bytes + 1023) / 1024);
    }

    private File newScratch() throws IOException {
        return Files.createTempDirectory(context.getCacheDir().toPath(), "index-job-").toFile();
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }

    private static String basename(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.substring(normalized.lastIndexOf('/') + 1);
    }

    private static Phrase message(IOException error) {
        return error instanceof IndexFailure ? ((IndexFailure) error).phrase : Phrase.UNAVAILABLE;
    }

    private synchronized boolean current(Job job) {
        Job now = load(job.id);
        return now != null && now.generation == job.generation && now.due != Long.MAX_VALUE;
    }

    private void ensureCurrent(Job job) throws InterruptedIOException {
        TorrentRanges.checkInterrupted();
        if (!current(job) || registry.find(job.id) == null) {
            throw new InterruptedIOException(Phrase.STOPPED.text());
        }
    }

    private synchronized void recordOrigin(Job job, String origin) {
        if (!current(job)) return;
        Job now = load(job.id);
        save(new Job(now.id, now.generation, now.failures, now.due, now.message, origin, now.signature)
                .withSelection(now.selection));
        sendUpdate();
    }

    private synchronized void recordSignature(Job job, SourceRegistry.Source source) {
        if (current(job)) save(load(job.id).withSignature(fingerprint(source)));
    }

    private synchronized void complete(Job job, Phrase message) {
        if (!current(job) || foreground == null) return;
        Active task = active.get(job.id);
        if (task == null || task.suspended) return;
        Job now = load(job.id);
        Job finished = new Job(job.id, job.generation, 0, Long.MAX_VALUE, message, now.origin, now.signature);
        if (selectionFile(now.selection) == null) {
            save(finished);
        } else if (state.edit().putString(job.id, payload(finished)).commit()) {
            // A process death after deleting the file must not leave a dangling
            // durable queue record that still expects to open it.
            deleteSelection(now.selection);
        }
        sendUpdate();
    }

    private synchronized void fail(Job job, Phrase message) {
        if (!current(job) || foreground == null) return;
        Active task = active.get(job.id);
        if (task == null || task.suspended) return;
        Job now = load(job.id);
        int tries = now.failures + 1;
        long due = nextRetry(tries);
        save(new Job(job.id, job.generation, tries, due, message, now.origin, now.signature)
                .withSelection(now.selection));
        sendUpdate();
    }

    private static long nextRetry(int failures) {
        return failures >= 3 ? Long.MAX_VALUE : System.currentTimeMillis()
                + TimeUnit.SECONDS.toMillis(failures == 1 ? 45 : 180);
    }

    private Job load(String id) {
        String value = state.getString(id, null);
        if (value == null) return null;
        try {
            JSONObject record = new JSONObject(value);
            return new Job(id, record.getLong("generation"), record.optInt("failures"), record.getLong("due"),
                    Phrase.read(record), record.optString("origin"),
                    record.optString("signature")).withSelection(record.optString("selection"));
        } catch (JSONException invalid) {
            return null;
        }
    }

    private void save(Job job) {
        state.edit().putString(job.id, payload(job)).apply();
    }

    private static String payload(Job job) {
        try {
            JSONObject record = new JSONObject().put("generation", job.generation).put("failures", job.failures)
                    .put("due", job.due).put("messageCode", job.message == null ? "" : job.message.name())
                    .put("origin", job.origin).put("signature", job.signature).put("selection", job.selection);
            return record.toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String fingerprint(SourceRegistry.Source source) {
        List<String> fields = new ArrayList<>();
        fields.add(Integer.toString(source.parts.size()));
        fields.addAll(source.parts);
        fields.add(Integer.toString(source.localIndices.size()));
        fields.addAll(source.localIndices);
        fields.addAll(source.magnets);
        return fingerprint(fields);
    }

    private static String fingerprint(List<String> fields) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                digest.update(field.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte item : digest.digest()) {
                hex.append(Character.forDigit((item >>> 4) & 15, 16));
                hex.append(Character.forDigit(item & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static final class Active {
        final Job job;
        Thread thread;
        volatile boolean suspended;
        Supplier<String> phase = Phrase.QUEUED_VERIFY::text;

        Active(Job job) { this.job = job; }
    }

    private static final class Job {
        final String id;
        final long generation;
        final int failures;
        final long due;
        final Phrase message;
        final String origin;
        final String signature;
        final String selection;

        Job(String id, long generation, int failures, long due, Phrase message, String origin, String signature) {
            this(id, generation, failures, due, message, origin, signature, "");
        }

        private Job(String id, long generation, int failures, long due, Phrase message,
                    String origin, String signature, String selection) {
            this.id = id;
            this.generation = generation;
            this.failures = failures;
            this.due = due;
            this.message = message;
            this.origin = origin;
            this.signature = signature;
            this.selection = selection;
        }

        Job withSignature(String value) {
            return new Job(id, generation, failures, due, message, origin, value, selection);
        }

        Job withSelection(String value) {
            return new Job(id, generation, failures, due, message, origin, signature, value);
        }

        static Job ready(String id, Job previous, String signature) {
            return new Job(id, previous == null ? 1 : previous.generation + 1, 0, 0,
                    Phrase.QUEUED, previous == null ? "" : previous.origin, signature,
                    previous == null ? "" : previous.selection);
        }
    }
}
