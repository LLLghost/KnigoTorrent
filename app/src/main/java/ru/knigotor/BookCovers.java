package ru.knigotor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class BookCovers {
    interface Callback {
        void loaded(Bitmap cover);
    }

    static final class Request {
        private volatile boolean cancelled;
        private FutureTask<Void> task;
        private ThreadPoolExecutor worker;

        synchronized void cancel() {
            cancelled = true;
            if (task != null) {
                task.cancel(true);
                worker.remove(task);
            }
        }

        private synchronized void runOn(ThreadPoolExecutor executor, Runnable work) {
            if (cancelled) return;
            task = new FutureTask<>(work, null);
            worker = executor;
            executor.execute(task);
        }
    }

    final class Discovery {
        private int lookups;

        private Discovery() {}

        Request load(String title, String author, String language, Callback callback) {
            return load(title, author, language, Collections.emptyList(), Collections.emptyList(), callback);
        }

        Request load(String title, String author, String language, List<String> titleAliases,
                     List<String> authorAliases, Callback callback) {
            return load(title, author, language, titleAliases, authorAliases, "", callback);
        }

        Request load(String title, String author, String language, List<String> titleAliases,
                     List<String> authorAliases, String verifiedFantlabWorkUrl, Callback callback) {
            return BookCovers.this.load(new Query(title, author, null, language, titleAliases, authorAliases,
                    verifiedFantlabWorkUrl), true, this, callback);
        }
        Request loadEdition(String title, String author, String isbn, String language,
                            BookMetadataHints.CoverIdentity identity, Callback callback) {
            return BookCovers.this.load(new Query(title, author, isbn, language, Collections.emptyList(),
                    Collections.emptyList(), "", identity), true, this, callback);
        }
    }

    private static final String PREFERENCES = "book-covers";
    private static final String ONLINE = "online";
    private static final int MAX_IMAGE_BYTES = 3 * 1024 * 1024;
    private static final int MAX_JSON_BYTES = 512 * 1024;
    private static final int MAX_IMAGE_EDGE = 640;
    private static final long MAX_DISK_BYTES = 24 * 1024 * 1024;
    private static final int MAX_DISK_ENTRIES = 256;
    private static final String MISSING_SUFFIX = ".v3.missing";
    private static final long MISSING_TTL = TimeUnit.HOURS.toMillis(24);
    private static final int DISCOVERY_PER_RENDER = 4;
    private static final int DISCOVERY_PER_WINDOW = 6;
    private static final long DISCOVERY_WINDOW = TimeUnit.MINUTES.toMillis(2);
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");
    private static final Pattern ISBN_SEPARATORS = Pattern.compile("[\\p{Pd}\\s]+");
    private static final Pattern OL_WORK = Pattern.compile("(?:/works/)?OL[0-9]{1,13}W");
    private static final Pattern FL_WORK = Pattern.compile("/work[0-9]{1,13}");
    private static final String OPEN_SEARCH = "https://openlibrary.org/search.json";
    private static final String OPEN_IMAGE = "https://covers.openlibrary.org/b/";
    private static final String FANT_API = "https://api.fantlab.ru";
    private static final RateLimit OPEN_LIBRARY = new RateLimit(1200);
    private static final RateLimit OPEN_COVERS = new RateLimit(1200);
    private static final RateLimit FANTLAB = new RateLimit(1200);
    private static final RateLimit FANT_COVERS = new RateLimit(1200);
    private static final RateLimit PUBLISHER_COVERS = new RateLimit(1200);
    private static final String ARTIFICIAL_CONDITION_ISBN = "9781250186928";
    private static BookCovers instance;

    private final Context app;
    private final File directory;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor cacheWorker = worker("cover-cache");
    private final ThreadPoolExecutor networkWorker = worker("cover-lookup");
    private final ThreadPoolExecutor discoveryWorker = worker("cover-discovery");
    private final Map<String, Long> discoveryLookups = new LinkedHashMap<>();
    private final Map<String, CompletableFuture<Bitmap>> online = new ConcurrentHashMap<>();
    private final LruCache<String, Bitmap> memory = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) {
            return value.getAllocationByteCount();
        }
    };

    static synchronized BookCovers get(Context context) {
        if (instance == null) instance = new BookCovers(context.getApplicationContext());
        return instance;
    }

    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(ONLINE, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(ONLINE, enabled).apply();
    }

    private BookCovers(Context context) {
        app = context;
        directory = new File(context.getCacheDir(), "book-covers-v1");
    }

    Request load(String title, String author, String isbn, String language, boolean allowNetwork, Callback callback) {
        return load(title, author, isbn, language, Collections.emptyList(), Collections.emptyList(),
                allowNetwork, callback);
    }

    Request load(String title, String author, String isbn, String language, List<String> titleAliases,
                 List<String> authorAliases, boolean allowNetwork, Callback callback) {
        return load(title, author, isbn, language, titleAliases, authorAliases, "", allowNetwork, callback);
    }

    Request load(String title, String author, String isbn, String language, List<String> titleAliases,
                 List<String> authorAliases, String verifiedFantlabWorkUrl, boolean allowNetwork, Callback callback) {
        return load(new Query(title, author, isbn, language, titleAliases, authorAliases, verifiedFantlabWorkUrl),
                allowNetwork, null, callback);
    }

    Request load(String title, String author, String isbn, String language, BookMetadataHints hints,
                 BookMetadataHints.CoverIdentity identity, boolean allowNetwork, Callback callback) {
        return load(new Query(title, author, isbn, language, hints.titles, hints.authors, hints.fantlabUrl, identity),
                allowNetwork, null, callback);
    }

    Discovery discovery() {
        return new Discovery();
    }

    private Request load(Query query, boolean allowNetwork, Discovery discovery, Callback callback) {
        String workKey = query.workKey();
        String key = query.identity != null && !query.identity.key.isEmpty() ? workKey
                : !query.isbn.isEmpty() ? digest("isbn\n" + query.isbn)
                : query.originalIsbn.isEmpty() ? workKey : digest("isbn\n" + query.originalIsbn);
        String alternate = key == null || key.equals(workKey) ? null : workKey;
        Request request = new Request();
        if (key == null) {
            reply(request, callback, null);
            return request;
        }
        String lookupKey = query.lookupKey(key);
        request.runOn(cacheWorker, () -> {
            Bitmap cover = cached(key);
            if (cover != null || !allowNetwork || !enabled(app) || missing(lookupKey)) {
                reply(request, callback, cover != null || alternate == null ? cover : cached(alternate));
                return;
            }
            runOnline(query, key, alternate, lookupKey, discovery, request, callback);
        });
        return request;
    }

    private void runOnline(Query query, String key, String alternate, String lookupKey, Discovery discovery,
                           Request request, Callback callback) {
        ThreadPoolExecutor worker = discovery == null ? networkWorker : discoveryWorker;
        request.runOn(worker, () -> {
            Bitmap result = cached(key);
            if (result != null || request.cancelled || !enabled(app) || missing(lookupKey)) {
                reply(request, callback, result != null || alternate == null ? result : cached(alternate));
                return;
            }
            CompletableFuture<Bitmap> pending = new CompletableFuture<>();
            CompletableFuture<Bitmap> existing = online.putIfAbsent(lookupKey, pending);
            if (existing != null) {
                existing.whenComplete((cover, unavailable) -> {
                    if (unavailable != null && discovery == null && !request.cancelled) {
                        runOnline(query, key, alternate, lookupKey, null, request, callback);
                    } else {
                        reply(request, callback, cover != null || alternate == null ? cover : cached(alternate));
                    }
                });
                return;
            }
            boolean retryExplicit = false;
            try {
                if (discovery == null || reserveDiscoveryLookup(discovery, key)) {
                    byte[] bytes = findCover(query);
                    checkInterrupted();
                    result = decode(bytes);
                    if (result != null) {
                        remember(key, result, bytes);
                        if (alternate != null && cached(alternate) == null) remember(alternate, result, bytes);
                    } else if (bytes == null) {
                        writeCache(lookupKey + MISSING_SUFFIX, new byte[0]);
                    }
                } else {
                    retryExplicit = true;
                }
            } catch (IOException unavailable) {
                retryExplicit = request.cancelled;
            } finally {
                online.remove(lookupKey, pending);
                if (retryExplicit) pending.completeExceptionally(new InterruptedIOException("Cover lookup skipped"));
                else pending.complete(result);
            }
            reply(request, callback, result != null || alternate == null ? result : cached(alternate));
        });
    }

    // The discovery worker claims a slot only after checking the caches and active lookups.
    private boolean reserveDiscoveryLookup(Discovery discovery, String key) {
        if (discovery.lookups >= DISCOVERY_PER_RENDER) return false;
        long now = SystemClock.elapsedRealtime();
        discoveryLookups.entrySet().removeIf(entry -> now - entry.getValue() >= DISCOVERY_WINDOW);
        if (discoveryLookups.size() >= DISCOVERY_PER_WINDOW || discoveryLookups.containsKey(key)) return false;
        discoveryLookups.put(key, now);
        discovery.lookups++;
        return true;
    }

    private void reply(Request request, Callback callback, Bitmap cover) {
        if (!request.cancelled) main.post(() -> {
            if (!request.cancelled) callback.loaded(cover);
        });
    }

    private interface Lookup {
        byte[] find() throws IOException;
    }

    private static byte[] findCover(Query query) throws IOException {
        List<Lookup> lookups = new ArrayList<>(4);
        if (query.identity != null && query.identity.collection) {
            if (query.identity.fantlabEdition > 0) {
                int edition = query.identity.fantlabEdition;
                lookups.add(() -> findFantlabEdition(edition));
                // These two e-book listings contain the same verified sets of stories.
                if (edition == 253933 || edition == 292244) {
                    String id = edition == 253933 ? "43640738" : "62505101";
                    lookups.add(() -> fetch(URI.create("https://cdn.litres.ru/pub/c/cover/" + id + ".jpg"),
                            "litres.ru", FANT_COVERS, MAX_IMAGE_BYTES, "image/*"));
                }
            }
            if (query.identity.editionQuery != null && query.identity.editionQuery.usable()) {
                lookups.add(() -> {
                    EditionMetadata.Edition verified = EditionMetadata.lookup(query.identity.editionQuery);
                    if (verified == null) return null;
                    byte[] image = fantlabImage(verified.cover);
                    if (dimensions(image) != null || query.isbn.isEmpty()) return image;
                    return openImage("isbn", query.isbn);
                });
            }
            return firstImage(lookups);
        }
        if (query.identity != null && !query.identity.publisherIsbn.isEmpty()) {
            String original = query.identity.publisherIsbn;
            // Do not fall back to a same-title Russian omnibus for a standalone work.
            lookups.add(() -> publisherCover(original));
            lookups.add(() -> openImage("isbn", original));
            return firstImage(lookups);
        }
        if (!query.isbn.isEmpty()) lookups.add(() -> openImage("isbn", query.isbn));
        if (!query.originalIsbn.isEmpty()) {
            // The standalone 2018 edition is listed by Macmillan and Open Library.
            lookups.add(() -> publisherCover(query.originalIsbn));
            if (!query.originalIsbn.equals(query.isbn)) lookups.add(() -> openImage("isbn", query.originalIsbn));
            lookups.add(() -> findFantlabWork(994841));
        } else if (!query.titleKey.isEmpty() && !query.authorKeys.isEmpty()) {
            boolean fantasyFirst = query.fantlabWork > 0 || cyrillic(query.title) || cyrillic(query.author);
            Lookup open = () -> findOpenLibrary(query);
            Lookup fantlab = query.fantlabWork > 0 ? () -> findFantlabWork(query.fantlabWork) : () -> findFantlab(query);
            lookups.add(fantasyFirst ? fantlab : open);
            lookups.add(fantasyFirst ? open : fantlab);
        }
        return firstImage(lookups);
    }

    private static byte[] publisherCover(String isbn) throws IOException {
        return fetch(URI.create("https://mpd-biblio-covers.imgix.net/" + isbn + ".jpg?w=420"),
                null, PUBLISHER_COVERS, MAX_IMAGE_BYTES, "image/*");
    }

    private static byte[] firstImage(List<Lookup> lookups) throws IOException {
        IOException failure = null;
        for (Lookup lookup : lookups) {
            try {
                byte[] image = lookup.find();
                if (dimensions(image) != null) return image;
            } catch (IOException unavailable) {
                checkInterrupted();
                failure = unavailable;
            }
        }
        if (failure != null) throw failure;
        return null;
    }

    private static byte[] findFantlab(Query query) throws IOException {
        String title = query.preferredTitle(true);
        long id = matchFantlab(searchFantlab(title + " " + query.preferredAuthor(true)), query);
        if (id == 0) id = matchFantlab(searchFantlab(title), query);
        return id <= 0 ? null : findFantlabWork(id);
    }

    private static JSONArray searchFantlab(String query) throws IOException {
        Object records = json(FANT_API + "/search-works?onlymatches=1&page=1&q="
                + encode(query), FANTLAB);
        if (records == null) return null;
        if (!(records instanceof JSONArray)) throw new IOException("Invalid FantLab search response");
        return (JSONArray) records;
    }

    private static byte[] findFantlabWork(long id) throws IOException {
        Object data = json(FANT_API + "/work/" + id, FANTLAB);
        if (data == null) return null;
        if (!(data instanceof JSONObject)) throw new IOException("Invalid FantLab work response");
        JSONObject work = (JSONObject) data;
        if (work.optLong("work_id", 0) != id) throw new IOException("Unexpected FantLab work");
        return fantlabImage(work.optString("image"));
    }

    private static byte[] findFantlabEdition(int id) throws IOException {
        Object data = json(FANT_API + "/edition/" + id, FANTLAB);
        if (!(data instanceof JSONObject)) return null;
        JSONObject edition = (JSONObject) data;
        if (edition.optInt("edition_id") != id) throw new IOException("Unexpected FantLab edition");
        return fantlabImage(edition.optString("image"));
    }

    private static byte[] fantlabImage(String location) throws IOException {
        if (location.isEmpty()) return null;
        if (location.startsWith("//")) location = "https:" + location;
        else if (location.startsWith("/")) location = "https://fantlab.ru" + location;
        else if (location.startsWith("http://")) location = "https://" + location.substring("http://".length());
        URI image = https(location);
        if (image == null) image = https("https://" + location);
        if (image == null || !fantHost(image.getHost())) return null;
        return fetch(image, "fantlab.ru", FANT_COVERS, MAX_IMAGE_BYTES, "image/*");
    }

    private static long matchFantlab(JSONArray works, Query query) {
        if (works == null) return 0;
        long match = 0;
        for (int index = 0; index < works.length(); index++) {
            JSONObject work = works.optJSONObject(index);
            if (work == null || isSeries(work.optString("name_show_im"))
                    || !matchesFantlabTitle(work, query)) continue;
            if (!query.matchesAuthors(splitAuthors(work.optString("all_autor_rusname")))
                    && !query.matchesAuthors(splitAuthors(work.optString("all_autor_name")))) continue;
            long id = work.optLong("work_id", 0);
            if (id <= 0) continue;
            if (match != 0 && match != id) return 0;
            match = id;
        }
        return match;
    }

    private static boolean matchesFantlabTitle(JSONObject work, Query query) {
        if (query.matchesTitle(work.optString("rusname")) || query.matchesTitle(work.optString("name"))) {
            return true;
        }
        for (String alternative : work.optString("altname").split(";")) {
            if (query.matchesTitle(alternative)) return true;
        }
        return false;
    }

    private static boolean isSeries(String value) {
        String type = normalize(value);
        return type.equals("серия") || type.equals("книжная серия") || type.endsWith("цикл");
    }

    private static byte[] findOpenLibrary(Query query) throws IOException {
        String url = OPEN_SEARCH + "?limit=15&fields=key,title,alternative_title,author_name,cover_i"
                + "&title=" + encode(query.preferredTitle(false)) + "&author=" + encode(query.preferredAuthor(false));
        if (!query.language.isEmpty()) url += "&lang=" + query.language;
        Object data = json(url, OPEN_LIBRARY);
        if (!(data instanceof JSONObject)) throw new IOException("Invalid Open Library search response");
        JSONArray records = ((JSONObject) data).optJSONArray("docs");
        if (records == null) throw new IOException("Invalid Open Library search results");
        long cover = matchOpenLibrary(records, query);
        return cover > 0 ? openImage("id", Long.toString(cover)) : null;
    }

    private static long matchOpenLibrary(JSONArray works, Query query) {
        String match = null;
        long cover = 0;
        for (int index = 0; index < works.length(); index++) {
            JSONObject work = works.optJSONObject(index);
            if (work == null || !query.matchesAuthors(strings(work.optJSONArray("author_name")))) {
                continue;
            }
            String key = work.optString("key");
            if (!OL_WORK.matcher(key).matches()) continue;
            if (!query.matchesTitle(work.optString("title"))) {
                boolean matchAlternative = false;
                for (String alternative : strings(work.optJSONArray("alternative_title"))) {
                    if (query.matchesTitle(alternative)) matchAlternative = true;
                }
                if (!matchAlternative) continue;
            }
            String workId = key.substring(key.lastIndexOf('/') + 1);
            if (match != null && !match.equals(workId)) return 0;
            match = workId;
            if (cover <= 0) cover = work.optLong("cover_i", 0);
        }
        return cover;
    }

    private static byte[] openImage(String kind, String value) throws IOException {
        return fetch(URI.create(OPEN_IMAGE + kind + "/" + value + "-M.jpg?default=false"),
                "archive.org", OPEN_COVERS, MAX_IMAGE_BYTES, "image/*");
    }

    private static Object json(String url, RateLimit rate) throws IOException {
        byte[] bytes = fetch(URI.create(url), null, rate, MAX_JSON_BYTES, "application/json");
        try {
            return bytes == null ? null : new JSONTokener(new String(bytes, StandardCharsets.UTF_8)).nextValue();
        } catch (JSONException malformed) {
            throw new IOException("Invalid cover metadata", malformed);
        }
    }

    private static byte[] fetch(URI location, String redirectDomain, RateLimit rate, int limit, String accept)
            throws IOException {
        URI current = location;
        long deadline = SystemClock.elapsedRealtime() + 6500;
        for (int redirect = 0; redirect <= 3; redirect++) {
            checkInterrupted();
            rate.await();
            checkDeadline(deadline);
            HttpURLConnection connection = (HttpURLConnection) current.toURL().openConnection();
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(3000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "KnigoTorrent (Android)");
            connection.setRequestProperty("Accept", accept);
            try {
                int status = connection.getResponseCode();
                checkInterrupted();
                if (status == 404 || status == 410) return null;
                if (status == 429 || status == 503) rate.postpone(connection.getHeaderField("Retry-After"));
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String target = connection.getHeaderField("Location");
                    URI parsed = uri(target);
                    URI next = parsed == null ? null : https(current.resolve(parsed).toString());
                    if (next == null || !sameOrTrusted(current, next, redirectDomain)) {
                        throw new IOException("Unexpected cover redirect");
                    }
                    current = next;
                    continue;
                }
                if (status != HttpURLConnection.HTTP_OK) throw new IOException("Cover HTTP " + status);
                return readBounded(connection, limit, deadline);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many cover redirects");
    }

    private static boolean sameOrTrusted(URI current, URI next, String domain) {
        String host = next.getHost().toLowerCase(Locale.ROOT);
        return host.equalsIgnoreCase(current.getHost()) || (domain != null
                && (host.equals(domain) || host.endsWith("." + domain)
                || (domain.equals("archive.org") && host.equals("covers.openlibrary.org"))));
    }

    private static byte[] readBounded(HttpURLConnection connection, int limit, long deadline) throws IOException {
        if (connection.getContentLengthLong() > limit) throw new IOException("Cover response is too large");
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int length;
            while ((length = input.read(buffer)) != -1) {
                checkInterrupted();
                checkDeadline(deadline);
                if (output.size() > limit - length) throw new IOException("Cover response is too large");
                output.write(buffer, 0, length);
            }
            return output.toByteArray();
        }
    }

    private Bitmap cached(String key) {
        File file = new File(directory, key + ".cover");
        Bitmap known = memory.get(key);
        if (known != null) {
            file.setLastModified(System.currentTimeMillis());
            return known;
        }
        long size = file.length();
        if (size <= 0 || size > MAX_IMAGE_BYTES) return null;
        try {
            Bitmap result = decode(Files.readAllBytes(file.toPath()));
            if (result != null) {
                file.setLastModified(System.currentTimeMillis());
                memory.put(key, result);
                return result;
            }
        } catch (IOException ignored) {
            return null;
        }
        file.delete();
        return null;
    }

    private boolean missing(String key) {
        long checked = new File(directory, key + MISSING_SUFFIX).lastModified();
        long age = System.currentTimeMillis() - checked;
        return checked > 0 && age >= 0 && age < MISSING_TTL;
    }

    private void remember(String key, Bitmap cover, byte[] bytes) {
        memory.put(key, cover);
        writeCache(key + ".cover", bytes);
        new File(directory, key + MISSING_SUFFIX).delete();
    }

    private synchronized void writeCache(String name, byte[] bytes) {
        File temporary = null;
        try {
            if (!directory.isDirectory() && !directory.mkdirs()) return;
            temporary = File.createTempFile("cover-", ".tmp", directory);
            Files.write(temporary.toPath(), bytes);
            Files.move(temporary.toPath(), new File(directory, name).toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            trim();
        } catch (IOException ignored) {
            // The image remains available in the memory cache.
        } finally {
            if (temporary != null) temporary.delete();
        }
    }

    private void trim() {
        File[] files = directory.listFiles((parent, name) -> name.endsWith(".cover") || name.endsWith(".missing")
                || (name.startsWith("cover-") && name.endsWith(".tmp")));
        if (files == null) return;
        long bytes = 0;
        for (File file : files) bytes += file.length();
        int entries = files.length;
        if (entries <= MAX_DISK_ENTRIES && bytes <= MAX_DISK_BYTES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            long size = file.length();
            if (file.delete()) {
                bytes -= size;
                entries--;
            }
            if (entries <= MAX_DISK_ENTRIES && bytes <= MAX_DISK_BYTES) break;
        }
    }

    private static BitmapFactory.Options dimensions(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_IMAGE_BYTES) return null;
        BitmapFactory.Options info = new BitmapFactory.Options();
        info.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, info);
        return info.outWidth >= 16 && info.outHeight >= 16 && info.outWidth <= 4096 && info.outHeight <= 4096
                && (long) info.outWidth * info.outHeight <= 12000000
                ? info : null;
    }

    private static Bitmap decode(byte[] bytes) {
        BitmapFactory.Options info = dimensions(bytes);
        if (info == null) return null;
        BitmapFactory.Options sampled = new BitmapFactory.Options();
        sampled.inSampleSize = 1;
        int edge = Math.max(info.outWidth, info.outHeight);
        while (edge / sampled.inSampleSize > MAX_IMAGE_EDGE) sampled.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, sampled);
    }

    private static ThreadPoolExecutor worker(String name) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                work -> new Thread(work, name));
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final class RateLimit {
        private final long interval;
        private long next;

        RateLimit(long interval) {
            this.interval = interval;
        }

        void await() throws IOException {
            while (true) {
                long delay;
                synchronized (this) {
                    long now = SystemClock.elapsedRealtime();
                    delay = next - now;
                    if (delay <= 0) {
                        next = now + interval;
                        return;
                    }
                }
                if (delay > 3000) throw new IOException("Cover service is rate-limited");
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Cover request cancelled");
                }
            }
        }

        synchronized void postpone(String header) {
            long delay = 60000;
            if (header != null) {
                try {
                    delay = TimeUnit.SECONDS.toMillis(Long.parseLong(header.trim()));
                } catch (NumberFormatException notSeconds) {
                    try {
                        delay = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toInstant().toEpochMilli() - System.currentTimeMillis();
                    } catch (DateTimeParseException ignored) {
                        // Use the default retry delay when the header is invalid.
                    }
                }
            }
            delay = Math.max(interval, Math.min(delay, TimeUnit.DAYS.toMillis(1)));
            next = Math.max(next, SystemClock.elapsedRealtime() + delay);
        }
    }

    static final class Query {
        final String title;
        final String author;
        final String language;
        final String isbn;
        final String originalIsbn;
        final long fantlabWork;
        final BookMetadataHints.CoverIdentity identity;
        final String titleKey;
        final List<String> authorKeys;
        final List<String> titles;
        final List<String> authors;
        final Set<String> acceptedTitles = new LinkedHashSet<>();

        Query(String title, String author, String isbn, String language,
              List<String> titleAliases, List<String> authorAliases, String verifiedFantlabWorkUrl) {
            this(title, author, isbn, language, titleAliases, authorAliases, verifiedFantlabWorkUrl, null);
        }

        Query(String title, String author, String isbn, String language, List<String> titleAliases,
              List<String> authorAliases, String verifiedFantlabWorkUrl, BookMetadataHints.CoverIdentity identity) {
            this.identity = identity;
            this.title = clean(title);
            this.author = clean(author);
            this.language = language(language);
            this.isbn = isbn(isbn);
            titleKey = normalize(this.title);
            authorKeys = authorKeys(splitAuthors(this.author));
            titles = candidates(this.title, titleAliases);
            authors = candidates(this.author, authorAliases);
            for (String candidate : titles) acceptedTitles.add(normalize(candidate));
            originalIsbn = knownOriginalEdition(titleKey, authorKeys);
            URI work = https(verifiedFantlabWorkUrl);
            fantlabWork = work != null && ("fantlab.ru".equalsIgnoreCase(work.getHost())
                    || "www.fantlab.ru".equalsIgnoreCase(work.getHost())) && FL_WORK.matcher(work.getPath()).matches()
                    ? Long.parseLong(work.getPath().substring("/work".length())) : 0;
        }

        String workKey() {
            if (identity != null && identity.known()) return digest("verified-cover-v1\n" + identity.key);
            if (identity != null && identity.collection) {
                return digest("collection-cover-v2\n" + identity.key
                        + (identity.editionQuery == null ? "" : "\n" + identity.editionQuery.coverKey()));
            }
            return titleKey.isEmpty() || authorKeys.isEmpty() ? null
                    : digest("book\n" + language + "\n" + titleKey + "\n" + String.join("\n", authorKeys));
        }

        String lookupKey(String key) {
            if ((identity != null && identity.known()) || !originalIsbn.isEmpty() || (fantlabWork == 0 && titles.size() <= 1 && authors.size() <= 1)) return key;
            return digest(key + "\n" + fantlabWork + "\n" + String.join("\n", titles) + "\n" + String.join("\n", authors));
        }

        boolean matchesTitle(String title) {
            return acceptedTitles.contains(normalize(title));
        }

        boolean matchesAuthors(List<String> names) {
            for (String candidate : authors) {
                if (MetadataNames.sameAuthors(splitAuthors(candidate), names)) return true;
            }
            return false;
        }

        String preferredTitle(boolean localized) {
            return preferred(titles, title, localized);
        }

        String preferredAuthor(boolean localized) {
            return preferred(authors, author, localized);
        }
    }

    private static String knownOriginalEdition(String title, List<String> authorKeys) {
        if (authorKeys.size() != 1) return "";
        String author = authorKeys.get(0);
        if (!(author.equals("martha wells") || author.equals("марта уэллс") || author.equals("веллс марта"))) return "";
        switch (title) {
            case "неестественная среда":
            case "неестественная среда лп":
            case "дневники бота убийцы неестественная среда":
            case "искусственное состояние":
            case "artificial condition":
                return ARTIFICIAL_CONDITION_ISBN;
            default:
                return "";
        }
    }

    private static List<String> candidates(String primary, List<String> aliases) {
        Set<String> keys = new LinkedHashSet<>();
        List<String> result = new ArrayList<>();
        if (!primary.isEmpty()) {
            keys.add(normalize(primary));
            result.add(primary);
        }
        for (String alias : aliases == null ? Collections.<String>emptyList() : aliases) {
            if (result.size() >= 6) break;
            String candidate = clean(alias);
            if (!candidate.isEmpty() && keys.add(normalize(candidate))) result.add(candidate);
        }
        return result;
    }

    private static String preferred(List<String> candidates, String fallback, boolean localized) {
        for (String candidate : candidates) {
            if (localized == cyrillic(candidate)) return candidate;
        }
        return fallback;
    }

    private static boolean cyrillic(String value) {
        return value.codePoints().anyMatch(character -> Character.UnicodeScript.of(character)
                == Character.UnicodeScript.CYRILLIC);
    }

    private static String language(String value) {
        if (value == null) return "";
        String word = value.trim().toLowerCase(Locale.ROOT);
        return word.matches("[a-z]{2}(?:[-_][a-z0-9]{2,8})*") ? word.substring(0, 2) : "";
    }

    private static String clean(String value) {
        return value != null && value.length() <= 350 ? value.trim() : "";
    }

    private static List<String> splitAuthors(String value) {
        return value == null ? Collections.emptyList() : Arrays.asList(value.split("[,;]+"));
    }

    private static List<String> strings(JSONArray values) {
        if (values == null) return Collections.emptyList();
        List<String> result = new ArrayList<>(values.length());
        for (int index = 0; index < values.length(); index++) {
            Object value = values.opt(index);
            if (value instanceof String) result.add((String) value);
        }
        return result;
    }

    private static List<String> authorKeys(List<String> authors) {
        List<String> keys = new ArrayList<>(authors.size());
        for (String author : authors) {
            String name = normalize(clean(author));
            if (name.isEmpty()) continue;
            String[] words = name.split(" ");
            Arrays.sort(words);
            keys.add(String.join(" ", words));
        }
        Collections.sort(keys);
        return new ArrayList<>(new LinkedHashSet<>(keys));
    }

    private static String normalize(String value) {
        return SEPARATORS.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll(" ").trim();
    }

    static String isbn(String value) {
        if (value == null || value.length() > 48) return "";
        String digits = ISBN_SEPARATORS.matcher(value).replaceAll("").toUpperCase(Locale.ROOT);
        if (digits.matches("[0-9]{9}[0-9X]")) {
            int checksum = 0;
            for (int index = 0; index < 10; index++) {
                char character = digits.charAt(index);
                checksum += (10 - index) * (character == 'X' ? 10 : character - '0');
            }
            if (checksum % 11 != 0) return "";
            String base = "978" + digits.substring(0, 9);
            return base + isbnCheckDigit(base);
        }
        return digits.matches("97[89][0-9]{10}") && isbnCheckDigit(digits) == digits.charAt(12) - '0' ? digits : "";
    }

    private static int isbnCheckDigit(String digits) {
        int sum = 0;
        for (int index = 0; index < 12; index++) sum += (index % 2 == 0 ? 1 : 3) * (digits.charAt(index) - '0');
        return (10 - sum % 10) % 10;
    }

    private static String digest(String value) {
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte item : MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))) {
                hex.append(Character.forDigit((item & 255) >> 4, 16)).append(Character.forDigit(item & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }

    private static URI uri(String value) {
        if (value == null || value.length() > 2500) return null;
        try {
            return new URI(value);
        } catch (URISyntaxException invalid) {
            return null;
        }
    }

    private static URI https(String value) {
        URI result = uri(value);
        return result != null && "https".equalsIgnoreCase(result.getScheme()) && result.getHost() != null
                && result.getUserInfo() == null && result.getFragment() == null
                && (result.getPort() == -1 || result.getPort() == 443) ? result : null;
    }

    private static boolean fantHost(String host) {
        return host != null && (host.equalsIgnoreCase("fantlab.ru") || host.equalsIgnoreCase("www.fantlab.ru")
                || host.equalsIgnoreCase("data.fantlab.ru") || host.equalsIgnoreCase("api.fantlab.ru"));
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cover request cancelled");
    }

    private static void checkDeadline(long deadline) throws SocketTimeoutException {
        if (SystemClock.elapsedRealtime() >= deadline) throw new SocketTimeoutException("Cover lookup timed out");
    }
}
