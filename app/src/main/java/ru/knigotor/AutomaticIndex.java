package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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

final class AutomaticIndex {
    private static final long MAX_INDEX_BYTES = 256L * 1024 * 1024;
    private static final int MAX_INDEX_TRIES = 3;
    private static final int MAX_MAGNET_TRIES = 2;
    private static final int MAX_NETWORK_JOBS = 3;
    private static final int MAGNET_TIMEOUT_SECONDS = 35;
    private static final long FIRST_BYTE_NANOS = TimeUnit.SECONDS.toNanos(55);
    private static final long NO_PROGRESS_NANOS = TimeUnit.SECONDS.toNanos(40);
    private static final String PAUSED = "Индексация приостановлена.";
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
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Runnable> listeners = new CopyOnWriteArraySet<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
            action -> daemon(action, "knigotor-index-local"));
    private final ExecutorService networkWorkers = Executors.newFixedThreadPool(MAX_NETWORK_JOBS,
            action -> daemon(action, "knigotor-index-network"));
    private final Map<String, Active> active = new HashMap<>();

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
    }

    private static Thread daemon(Runnable action, String name) {
        Thread thread = new Thread(action, name);
        thread.setDaemon(true);
        return thread;
    }

    synchronized void resume() {
        for (SourceRegistry.Source source : registry.all()) {
            if (!source.opds()) queue(source, false);
        }
        schedule();
        sendUpdate();
    }

    synchronized void enqueue(List<SourceRegistry.Source> sources) {
        for (SourceRegistry.Source source : sources) {
            if (!source.opds()) queue(source, false);
        }
        schedule();
        sendUpdate();
    }

    void retry(SourceRegistry.Source source) {
        retryAll(Collections.singletonList(source));
    }

    synchronized void retryAll(List<SourceRegistry.Source> sources) {
        for (SourceRegistry.Source source : sources) {
            Active task = active.get(source.id);
            if (!source.opds() && (task == null || !current(task.job))) queue(source, true);
        }
        schedule();
        sendUpdate();
    }

    private void queue(SourceRegistry.Source source, boolean forced) {
        Job old = load(source.id);
        String signature = fingerprint(source);
        if (old != null && !forced) {
            if (signature.equals(old.signature)) return;
            if (old.signature.isEmpty() && (old.failures == 0 || old.due != Long.MAX_VALUE
                    || PAUSED.equals(old.message))) {
                long due = old.due;
                if (old.failures > 0 && due != Long.MAX_VALUE) {
                    due = Math.min(due, nextRetry(old.failures));
                }
                save(new Job(old.id, old.generation, old.failures, due, old.message, old.origin, signature));
                return;
            }
        }
        save(Job.ready(source.id, old, signature));
        stopActive(source.id);
    }

    synchronized void cancel(String sourceId) {
        Job job = load(sourceId);
        if (job == null) return;
        save(new Job(sourceId, job.generation + 1, job.failures, Long.MAX_VALUE,
                PAUSED, job.origin, job.signature));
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
        schedule();
        sendUpdate();
    }

    synchronized String status(String sourceId) {
        Active task = active.get(sourceId);
        if (task != null && current(task.job)) return task.phase;
        Job job = load(sourceId);
        if (job == null || job.message == null) return null;
        long remaining = job.due - System.currentTimeMillis();
        if (job.failures > 0 && job.due != Long.MAX_VALUE && remaining > 0) {
            long seconds = (remaining + 999) / 1000;
            return job.message + " · повтор через " + (seconds < 60 ? seconds + " с" : (seconds + 59) / 60 + " мин");
        }
        return job.message;
    }

    synchronized boolean processing(String sourceId) {
        Active task = active.get(sourceId);
        if (task != null && current(task.job)) return true;
        Job job = load(sourceId);
        return job != null && job.due <= System.currentTimeMillis();
    }

    synchronized boolean active() {
        return preparing || !active.isEmpty() || nextDue() <= System.currentTimeMillis();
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
        if (preparing) return;
        if (wake != null) wake.cancel(false);
        long due = nextDue();
        wake = due == Long.MAX_VALUE ? null
                : executor.schedule(this::drain, Math.max(0, due - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
    }

    private void drain() {
        List<Active> jobs = new ArrayList<>();
        synchronized (this) {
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
                if (attempt(task, "Проверяю сохранённые данные…", () -> prepare(task.job))) network.add(task);
            }
        } finally {
            synchronized (this) {
                preparing = false;
                for (Active task : network) networkWorkers.execute(() -> attempt(task, "Подключаюсь к раздаче…", () -> {
                    prepareOnline(task.job);
                    return false;
                }));
                schedule();
                sendUpdate();
            }
        }
    }

    private interface Work { boolean run() throws IOException; }

    private boolean attempt(Active task, String label, Work work) {
        Job job = task.job;
        synchronized (this) {
            if (active.get(job.id) != task) return false;
            if (!current(job) || registry.find(job.id) == null) {
                active.remove(job.id);
                schedule();
                return false;
            }
            task.thread = Thread.currentThread();
            task.phase = label;
            sendUpdate();
        }
        boolean needsNetwork = false;
        try {
            needsNetwork = work.run();
        } catch (InterruptedIOException cancelled) {
            // Cancellation changes the job generation. A socket timeout can still be retried.
            if (!Thread.currentThread().isInterrupted()) fail(job, message(cancelled));
        } catch (IOException unavailable) {
            fail(job, message(unavailable));
        } catch (RuntimeException | LinkageError failed) {
            fail(job, "Не удалось открыть метаданные или индекс.");
        } finally {
            synchronized (this) {
                task.thread = null;
                Thread.interrupted();
                needsNetwork = needsNetwork && current(job) && registry.find(job.id) != null;
                if (needsNetwork) task.phase = "В очереди на загрузку…";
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

    private synchronized void update(Job job, String phase) {
        Active task = active.get(job.id);
        if (task == null || task.job.generation != job.generation || phase.equals(task.phase)) return;
        task.phase = phase;
        sendUpdate();
    }

    private boolean prepare(Job job) throws IOException {
        ensureCurrent(job);
        SourceRegistry.Source source = registry.find(job.id);
        if (source == null) throw new InterruptedIOException("Источник отключён.");
        if (source.parts.isEmpty()) {
            if (source.magnets.isEmpty()) {
                complete(job, "Для индекса нужен файл раздачи или magnet.");
                return false;
            }
            // A pending magnet has no torrent paths until BEP 9 resolves.
            return true;
        }

        TorrentLibrary library = new TorrentLibrary(source, metainfo);
        String key = library.primary.meta.key;
        CatalogStores.recordKey(context, job.id, key);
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
        if (source == null) throw new InterruptedIOException("Источник отключён.");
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
                update(job, "Получаю метаданные magnet…");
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
        if (nextIndexMagnet(source, triedMagnets) != null) throw new IOException("Некоторые дополнения magnet ещё недоступны.");
        if (!source.parts.isEmpty() && load(job.id).origin.equals("direct")) {
            complete(job, "Доступны отдельные файлы. Для остальных книг нужен INPX.");
        } else {
            complete(job, "В раздаче не найден индекс INPX.");
        }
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
                    new IdleBudget(job, "Оглавление ISO", 0));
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
        if (index.size <= 0 || index.size > MAX_INDEX_BYTES) throw new IOException("Недопустимый размер INPX.");
        ensureCurrent(job);
        File scratch = newScratch();
        try {
            File raw = new File(scratch, "catalog.inpx");
            File available = network ? sourceCache(job) : cachedDirectory(job, index);
            if (available == null) throw new IOException("Сохранённые куски индекса недоступны.");
            IdleBudget transfer = new IdleBudget(job, network ? "Индекс" : "Читаю индекс из кэша", index.size);
            try (TorrentRanges ranges = ranges(index.part, scratch, available, network, transfer);
                 OutputStream output = transfer.track(new FileOutputStream(raw))) {
                index.copy(ranges, output);
            }
            install(job, library, raw, "torrent:" + index.token());
        } finally {
            deleteTree(scratch);
        }
    }

    private void install(Job job, TorrentLibrary library, File index, String origin) throws IOException {
        if (!index.isFile() || index.length() <= 0 || index.length() > MAX_INDEX_BYTES) {
            throw new IOException("Локальный INPX отсутствует или превышает лимит.");
        }
        ensureCurrent(job);
        String key = library.primary.meta.key;
        update(job, "Индексирую книги для поиска…");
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
            throw new IOException("Для этой ссылки нужны метаданные BitTorrent v1.");
        }
        String hash = parsed.get(0).key;
        SourceRegistry.Source current = registry.find(source.id);
        if (current == null) throw new InterruptedIOException("Источник отключён.");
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
                throw new IOException("Полученные метаданные не совпадают с magnet-ссылкой.");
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
        final String label;
        final long total;
        long lastData = System.nanoTime();
        long lastStatus;
        long completed;
        long piece = -1;
        int received;
        int peers;
        boolean seenBytes;

        IdleBudget(Job job, String label, long total) {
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
                throw new IOException("Пиры не передают нужные части индекса.");
            }
            publish(now, bytes, size);
        }

        private void publish(long now, int bytes, int size) {
            if (lastStatus != 0 && now - lastStatus < TimeUnit.SECONDS.toNanos(2)) return;
            lastStatus = now;
            String done = total > 0 && completed > 0 ? " · " + amount(completed) + " / " + amount(total)
                    : bytes > 0 && size > 0 ? " · блок " + amount(bytes) + " / " + amount(size) : "";
            String network = peers > 0 ? " · пиров " + peers
                    : !seenBytes && completed == 0 ? " · ищу пиров" : "";
            AutomaticIndex.this.update(job, label + done + network);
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
            if (!current(job)) throw new InterruptedIOException("Индексация остановлена.");
        }
    }

    private static final class NoPeers extends IOException {
        private static final long serialVersionUID = 1L;

        NoPeers() { super("Пиры для индекса пока недоступны."); }
    }

    private static String amount(long bytes) {
        return bytes >= 1024 * 1024 ? String.format(Locale.ROOT, "%.1f МиБ", bytes / 1048576.0)
                : (bytes + 1023) / 1024 + " КиБ";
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

    private static String message(IOException error) {
        String text = error.getMessage();
        return text == null || text.isEmpty() ? "Индекс пока недоступен." : text;
    }

    private synchronized boolean current(Job job) {
        Job now = load(job.id);
        return now != null && now.generation == job.generation && now.due != Long.MAX_VALUE;
    }

    private void ensureCurrent(Job job) throws InterruptedIOException {
        TorrentRanges.checkInterrupted();
        if (!current(job) || registry.find(job.id) == null) {
            throw new InterruptedIOException("Индексация остановлена.");
        }
    }

    private synchronized void recordOrigin(Job job, String origin) {
        if (!current(job)) return;
        Job now = load(job.id);
        save(new Job(now.id, now.generation, now.failures, now.due, now.message, origin, now.signature));
        sendUpdate();
    }

    private synchronized void recordSignature(Job job, SourceRegistry.Source source) {
        if (current(job)) save(load(job.id).withSignature(fingerprint(source)));
    }

    private synchronized void complete(Job job, String message) {
        if (!current(job)) return;
        Job now = load(job.id);
        save(new Job(job.id, job.generation, 0, Long.MAX_VALUE, message, now.origin, now.signature));
        sendUpdate();
    }

    private synchronized void fail(Job job, String message) {
        if (!current(job)) return;
        Job now = load(job.id);
        int tries = now.failures + 1;
        long due = nextRetry(tries);
        save(new Job(job.id, job.generation, tries, due, message, now.origin, now.signature));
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
                    record.isNull("message") ? null : record.optString("message"), record.optString("origin"),
                    record.optString("signature"));
        } catch (JSONException invalid) {
            return null;
        }
    }

    private void save(Job job) {
        try {
            JSONObject record = new JSONObject().put("generation", job.generation).put("failures", job.failures)
                    .put("due", job.due).put("message", job.message == null ? JSONObject.NULL : job.message)
                    .put("origin", job.origin).put("signature", job.signature);
            state.edit().putString(job.id, record.toString()).apply();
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
        String phase = "В очереди на проверку…";

        Active(Job job) { this.job = job; }
    }

    private static final class Job {
        final String id;
        final long generation;
        final int failures;
        final long due;
        final String message;
        final String origin;
        final String signature;

        Job(String id, long generation, int failures, long due, String message, String origin, String signature) {
            this.id = id;
            this.generation = generation;
            this.failures = failures;
            this.due = due;
            this.message = message;
            this.origin = origin;
            this.signature = signature;
        }

        Job withSignature(String value) {
            return new Job(id, generation, failures, due, message, origin, value);
        }

        static Job ready(String id, Job previous, String signature) {
            return new Job(id, previous == null ? 1 : previous.generation + 1, 0, 0,
                    "В очереди на индексацию…", previous == null ? "" : previous.origin, signature);
        }
    }
}
