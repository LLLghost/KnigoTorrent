package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/** Fixed public bibliographic feeds. No local search or reading data enters a request. */
final class OpenDiscoveryCollections {
    private static final String SOURCE = "Open Library";
    private static final String HOST = "openlibrary.org";
    private static final String PREFS = "discovery-public-feeds-v1";
    private static final String SERVER_RETRY = "serverRetryAt";
    private static final int MAX_FETCHES = 2;
    private static final int MAX_ENTRIES = 24;
    private static final int MAX_EXAMINED = 64;
    private static final int MAX_AUTHORS = 4;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 3000;
    private static final int TOTAL_READ_MS = 5000;
    private static final long REQUEST_SPACING_MS = 1100;
    private static final long FRESH_MS = TimeUnit.DAYS.toMillis(7);
    private static final long FAILED_RETRY_MS = TimeUnit.HOURS.toMillis(4);

    private static final Definition[] DEFINITIONS = {
            // This is the exact awards field used by Open Library's curated Best Novel collection,
            // not the broader community subject "Hugo Award Winner" that mixes categories.
            new Definition("open-library-hugo-best-novel", R.string.discovery_online_hugo, "",
                    "https://openlibrary.org/search.json?q=" + query(
                    "subject:\"award:hugo_award=novel\" -subject:\"content_warning:cover\"")
                            + "&sort=new&fields=key,title,author_name&limit=" + MAX_ENTRIES, true),
            subject("fantasy", R.string.discovery_online_fantasy, "sf_fantasy"),
            subject("science_fiction", R.string.discovery_online_science_fiction, "sf"),
            subject("detective_and_mystery_stories", R.string.discovery_online_mystery, "")
    };

    private static long lastRequestElapsed = -1;

    private OpenDiscoveryCollections() {}

    static final class Group {
        final String id;
        final int titleRes;
        final List<Entry> entries;
        final String source;
        final String genre;

        private Group(Definition definition, List<Entry> entries) {
            id = definition.id;
            titleRes = definition.titleRes;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            source = SOURCE;
            genre = definition.genre;
        }
    }

    static final class Entry {
        final String title;
        final List<String> authors;

        Entry(String title, List<String> authors) {
            this.title = title;
            this.authors = Collections.unmodifiableList(new ArrayList<>(authors));
        }
    }

    private static final class Definition {
        final String id;
        final int titleRes;
        final String genre;
        final URI uri;
        final boolean search;

        Definition(String id, int titleRes, String genre, String endpoint, boolean search) {
            this.id = id;
            this.titleRes = titleRes;
            this.genre = genre;
            this.uri = URI.create(endpoint);
            this.search = search;
        }

        String payloadKey() { return id + ".payload"; }
        String savedKey() { return id + ".savedAt"; }
        String attemptKey() { return id + ".attemptedAt"; }
    }

    private static Definition subject(String name, int titleRes, String genre) {
        return new Definition("open-library-" + name, titleRes, genre,
                "https://openlibrary.org/subjects/" + name + ".json?limit=" + MAX_ENTRIES, false);
    }

    /** Call only from a background executor; repeated visits amortize discovery refreshes. */
    static synchronized List<Group> load(Context context) {
        SharedPreferences preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Map<Definition, List<Entry>> available = new LinkedHashMap<>();
        for (Definition definition : DEFINITIONS) {
            available.put(definition, unpack(preferences.getString(definition.payloadKey(), "")));
        }

        long now = System.currentTimeMillis();
        long retryAt = preferences.getLong(SERVER_RETRY, 0);
        if (retryAt <= now || retryAt > now + TimeUnit.DAYS.toMillis(1)) {
            int attempts = 0;
            for (Definition definition : DEFINITIONS) {
                if (Thread.currentThread().isInterrupted() || attempts >= MAX_FETCHES) break;
                long savedAt = preferences.getLong(definition.savedKey(), 0);
                long attemptedAt = preferences.getLong(definition.attemptKey(), 0);
                if ((!available.get(definition).isEmpty() && recent(now, savedAt, FRESH_MS))
                        || recent(now, attemptedAt, FAILED_RETRY_MS)) continue;

                attempts++;
                try {
                    paceRequests();
                    preferences.edit().putLong(definition.attemptKey(), System.currentTimeMillis()).apply();
                    String response = fetch(definition.uri);
                    List<Entry> parsed = definition.search ? parseSearch(response) : parseSubjects(response);
                    // Empty/changed responses must not clear a last-known-good public feed.
                    if (!parsed.isEmpty()) {
                        long saved = System.currentTimeMillis();
                        preferences.edit().putString(definition.payloadKey(), pack(parsed))
                                .putLong(definition.savedKey(), saved).apply();
                        available.put(definition, parsed);
                    }
                } catch (ServerBackoff slowDown) {
                    preferences.edit().putLong(SERVER_RETRY, slowDown.until).apply();
                    break;
                } catch (InterruptedIOException stop) {
                    if (Thread.currentThread().isInterrupted()) break;
                    // A socket timeout is not cancellation unless this thread was interrupted.
                } catch (IOException | JSONException ignored) {
                    // Offline, temporary outages and unknown response shapes use the last good feed.
                }
            }
        }

        List<Group> groups = new ArrayList<>();
        for (Map.Entry<Definition, List<Entry>> feed : available.entrySet()) {
            if (!feed.getValue().isEmpty()) groups.add(new Group(feed.getKey(), feed.getValue()));
        }
        return Collections.unmodifiableList(groups);
    }

    private static boolean recent(long now, long before, long duration) {
        return before > 0 && now >= before && now - before < duration;
    }

    private static void paceRequests() throws InterruptedIOException {
        checkInterrupted();
        long elapsed = SystemClock.elapsedRealtime();
        long delay = lastRequestElapsed < 0 ? 0 : REQUEST_SPACING_MS - (elapsed - lastRequestElapsed);
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Discovery refresh interrupted");
            }
        }
        checkInterrupted();
        lastRequestElapsed = SystemClock.elapsedRealtime();
    }

    private static String fetch(URI uri) throws IOException {
        if (!"https".equals(uri.getScheme()) || !HOST.equals(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getPort() != -1 || uri.getFragment() != null) {
            throw new IOException("Unexpected discovery endpoint");
        }
        HttpsURLConnection connection = (HttpsURLConnection) uri.toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("User-Agent", "Booktor Android (https://github.com/LLLghost/KnigoTorrent)");
            int status = connection.getResponseCode();
            if (status == 429 || (status == 503 && connection.getHeaderField("Retry-After") != null)) {
                throw new ServerBackoff(connection.getHeaderField("Retry-After"));
            }
            if (status != 200 || connection.getContentLengthLong() > MAX_RESPONSE_BYTES) {
                throw new IOException("Discovery feed unavailable");
            }
            long deadline = SystemClock.elapsedRealtime() + TOTAL_READ_MS;
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                while (true) {
                    checkInterrupted();
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        throw new InterruptedIOException("Discovery feed timed out");
                    }
                    int count = input.read(buffer);
                    if (count < 0) break;
                    if (output.size() > MAX_RESPONSE_BYTES - count) {
                        throw new IOException("Discovery feed too large");
                    }
                    output.write(buffer, 0, count);
                }
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Discovery refresh interrupted");
        }
    }

    static List<Entry> parseSubjects(String json) throws JSONException {
        return parseEntries(new JSONObject(json).getJSONArray("works"), "authors", "name");
    }

    static List<Entry> parseSearch(String json) throws JSONException {
        return parseEntries(new JSONObject(json).getJSONArray("docs"), "author_name", "");
    }

    private static List<Entry> parseEntries(JSONArray rows, String authorField, String nestedName) {
        Set<String> keys = new LinkedHashSet<>();
        Set<String> identities = new LinkedHashSet<>();
        List<Entry> result = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.length(), MAX_EXAMINED) && result.size() < MAX_ENTRIES; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String title = clean(row.opt("title"), 300);
            if (title.isEmpty()) continue;

            JSONArray authors = row.optJSONArray(authorField);
            Set<String> names = new LinkedHashSet<>();
            for (int a = 0; authors != null && a < authors.length() && a < 16 && names.size() < MAX_AUTHORS; a++) {
                JSONObject named = nestedName.isEmpty() ? null : authors.optJSONObject(a);
                Object raw = nestedName.isEmpty() ? authors.opt(a) : named == null ? null : named.opt(nestedName);
                String name = clean(raw, 180);
                if (!name.isEmpty()) names.add(name);
            }
            // Title-only results are ambiguous in the user's catalog.
            if (names.isEmpty()) continue;
            String key = clean(row.opt("key"), 100);
            if (key.startsWith("/works/")) key = key.substring("/works/".length());
            if (!key.isEmpty() && keys.contains(key)) continue;
            List<String> ordered = new ArrayList<>();
            for (String name : names) ordered.add(name.toLowerCase(Locale.ROOT));
            Collections.sort(ordered);
            String identity = title.toLowerCase(Locale.ROOT) + "\n" + String.join("\n", ordered);
            if (!identities.add(identity)) continue;
            if (!key.isEmpty()) keys.add(key);
            result.add(new Entry(title, new ArrayList<>(names)));
        }
        return result;
    }

    private static String clean(Object value, int max) {
        if (!(value instanceof String)) return "";
        String text = ((String) value).trim();
        if (text.length() > max) return "";
        return text.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}\\s]+", " ").trim();
    }

    private static String pack(List<Entry> entries) throws JSONException {
        JSONArray rows = new JSONArray();
        for (Entry entry : entries) {
            rows.put(new JSONObject().put("title", entry.title).put("authors", new JSONArray(entry.authors)));
        }
        return rows.toString();
    }

    private static List<Entry> unpack(String compact) {
        if (compact.isEmpty() || compact.length() > MAX_RESPONSE_BYTES) return Collections.emptyList();
        try {
            return parseEntries(new JSONArray(compact), "authors", "");
        } catch (JSONException invalid) {
            return Collections.emptyList();
        }
    }

    private static String query(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static final class ServerBackoff extends IOException {
        private static final long serialVersionUID = 1L;
        final long until;

        ServerBackoff(String retryAfter) {
            long now = System.currentTimeMillis();
            long delay = FAILED_RETRY_MS;
            if (retryAfter != null) {
                try {
                    delay = TimeUnit.SECONDS.toMillis(Long.parseLong(retryAfter.trim()));
                } catch (NumberFormatException notSeconds) {
                    try {
                        delay = ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toInstant().toEpochMilli() - now;
                    } catch (RuntimeException ignored) {
                        // Preserve the conservative fallback for malformed headers.
                    }
                }
            }
            until = now + Math.max(TimeUnit.MINUTES.toMillis(1), Math.min(delay, TimeUnit.DAYS.toMillis(1)));
        }
    }
}
