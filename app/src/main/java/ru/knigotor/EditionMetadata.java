package ru.knigotor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.TorrentRanges;

/** Matches a compilation as an edition, not as the first work with the same title. */
final class EditionMetadata {
    static final String PROVIDER = "fantlab-collection";
    private static final String API = "https://api.fantlab.ru";
    private static final Pattern TYPE = Pattern.compile(
            "(?:^| )(?:сборник|антология|омнибус|собрание сочинений|collection|anthology|omnibus)(?: |$)");
    private static final Pattern ROLE = Pattern.compile("(?i)\\[/?(?:autor|person|work)(?:=[0-9]+)?\\]");
    private static final Pattern CONTENT_WORK = Pattern.compile("href=['\"]/work([1-9][0-9]{0,10})['\"][^>]*>([^<]+)<");
    private static final Map<Query, CacheEntry> CACHE = new LinkedHashMap<Query, CacheEntry>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Query, CacheEntry> eldest) {
            return size() > 96;
        }
    };

    static final class Query {
        final String displayTitle;
        final String title;
        final String authors;
        final String language;
        final String isbn;

        Query(Inpx.Book book, String isbn) {
            displayTitle = WorkIdentity.of("", book).title;
            title = titleKey(displayTitle);
            authors = authorKey(book.author);
            language = BookLanguages.key(book.language);
            this.isbn = BookCovers.isbn(isbn);
        }

        boolean usable() {
            return title.length() >= 3 && displayTitle.length() <= 240
                    && (!isbn.isEmpty() || (!authors.isEmpty() && !language.isEmpty()));
        }

        String coverKey() {
            return isbn + "\n" + title + "\n" + authors + "\n" + language;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Query)) return false;
            Query that = (Query) other;
            return isbn.equals(that.isbn) && title.equals(that.title)
                    && authors.equals(that.authors) && language.equals(that.language);
        }

        @Override public int hashCode() {
            return Objects.hash(isbn, title, authors, language);
        }
    }

    static final class Edition {
        final long id;
        final long collectionWork;
        final String cover;
        final String description;
        final List<Long> works;

        Edition(long id, long collectionWork, String cover, String description, List<Long> works) {
            this.id = id;
            this.collectionWork = collectionWork;
            this.cover = cover;
            this.description = description;
            this.works = works;
        }

        String url() {
            return "https://fantlab.ru/edition" + id;
        }
    }

    private static final class CacheEntry {
        final Edition edition;
        final long saved = System.nanoTime();

        CacheEntry(Edition edition) { this.edition = edition; }

        boolean fresh() {
            return System.nanoTime() - saved < TimeUnit.MINUTES.toNanos(edition == null ? 5 : 60);
        }
    }

    static Edition lookup(Query query) throws IOException {
        TorrentRanges.checkInterrupted();
        if (!query.usable()) return null;
        synchronized (CACHE) {
            CacheEntry value = CACHE.get(query);
            if (value != null && value.fresh()) return value.edition;
        }
        Edition found = lookup(query, new BookAnnotationProvider.OnlineRequest());
        synchronized (CACHE) { CACHE.put(query, new CacheEntry(found)); }
        return found;
    }

    static Edition lookup(Query query, BookAnnotationProvider.Request request) throws IOException {
        TorrentRanges.checkInterrupted();
        if (!query.usable()) return null;
        String input = query.isbn.isEmpty()
                ? query.displayTitle + " " + query.authors : query.isbn;
        JSONObject envelope = search(input, request);
        if (envelope == null) return null;
        if (total(envelope) == 0 && query.isbn.startsWith("978")) {
            // Some older books are indexed under the original ten-digit identifier only.
            envelope = search(isbn10(query.isbn), request);
            if (envelope == null) return null;
        }
        JSONArray candidates = envelope.optJSONArray("matches");
        // An incomplete search cannot prove uniqueness.
        int total = total(envelope);
        if (candidates == null || candidates.length() > 25 || total != candidates.length()) return null;
        long selected = 0;
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject item = candidates.optJSONObject(i);
            if (item == null || !query.title.equals(titleKey(item.optString("name")))) continue;
            if (query.isbn.isEmpty() && !query.authors.equals(authorKey(item.optString("autors")))) continue;
            long id = item.optLong("edition_id");
            if (id <= 0 || id > 99999999999L) continue;
            if (selected != 0 && selected != id) return null;
            selected = id;
        }
        if (selected == 0) return null;
        Object detail = request.get(API + "/edition/" + selected + "?content=1");
        if (!(detail instanceof JSONObject)) return null;
        JSONObject record = (JSONObject) detail;
        if (record.optLong("edition_id") != selected
                || !query.title.equals(titleKey(record.optString("edition_name")))) return null;
        String language = BookLanguages.key(record.optString("lang_code"));
        if (!query.language.isEmpty() && !query.language.equals(language)) return null;
        if (!isCollection(record.optString("edition_type")) && !collectionTypes(record.optJSONArray("edition_type_plus"))) {
            return null;
        }
        if (!query.isbn.isEmpty()) {
            if (!hasIsbn(record.optJSONArray("isbns"), query.isbn)) return null;
        } else {
            JSONObject creators = record.optJSONObject("creators");
            if (creators == null || !query.authors.equals(creatorKey(creators.optJSONArray("authors")))) return null;
        }
        String description = BookAnnotationProvider.cleanText(record.optString("description", ""));
        if (description.isEmpty()) description = contents(record.optJSONArray("content"));
        return new Edition(selected, record.optLong("edition_work_id", 0), record.optString("image", ""),
                description, editionWorks(record.optJSONArray("content")));
    }

    private static JSONObject search(String input, BookAnnotationProvider.Request request) throws IOException {
        Object data = request.get(API + "/search-editions?page=1&onlymatches=0&q="
                + URLEncoder.encode(input, StandardCharsets.UTF_8.name()));
        return data instanceof JSONObject ? (JSONObject) data : null;
    }

    private static int total(JSONObject envelope) {
        return envelope.optInt("total_found", envelope.optInt("total", -1));
    }

    private static String isbn10(String isbn13) {
        String base = isbn13.substring(3, 12);
        int weighted = 0;
        for (int i = 0; i < base.length(); i++) weighted += (10 - i) * (base.charAt(i) - '0');
        int check = (11 - weighted % 11) % 11;
        return base + (check == 10 ? "X" : Integer.toString(check));
    }

    static CatalogDb.Rating rating(Inpx.Book book, Edition edition, long now) throws IOException {
        return rating(book, edition, now, new BookAnnotationProvider.OnlineRequest());
    }

    static CatalogDb.Rating rating(Inpx.Book book, Edition edition, long now,
                                   BookAnnotationProvider.Request request) throws IOException {
        if (edition != null) {
            boolean linked = edition.collectionWork > 0 && edition.collectionWork <= 99999999999L;
            long id = linked ? edition.collectionWork : matchingCollectionWork(book, edition, request);
            Object data = id <= 0 ? null : request.get(API + "/work/" + id + (linked ? "" : "/extended"));
            if (data instanceof JSONObject) {
                JSONObject work = (JSONObject) data;
                // FantLab's edition_work_id means identical contents. Independently
                // require the linked entity to be a collection, not a component novel.
                if (work.optLong("work_id") == id && (isCollection(work.optString("work_type"))
                        || isCollection(work.optString("work_type_name")))
                        && (linked || edition.works.equals(workChildren(work.optJSONArray("children"))))) {
                    JSONObject stats = work.optJSONObject("rating");
                    long count = work.optLong("val_voters", stats == null ? 0 : stats.optLong("voters"));
                    double score = stats == null ? Double.NaN : stats.optDouble("rating");
                    if (!(score > 0 && score <= 10)) score = work.optDouble("val_midmark_by_weight");
                    if (!(score > 0 && score <= 10)) score = work.optDouble("val_midmark");
                    if (count > 0 && score > 0 && score <= 10) {
                        return new CatalogDb.Rating(book.archive, book.file, score, count, PROVIDER,
                                "https://fantlab.ru/work" + id, now);
                    }
                }
            }
        }
        return new CatalogDb.Rating(book.archive, book.file, null, 0, BookRatings.NO_COLLECTION_MATCH, "", now);
    }

    private static long matchingCollectionWork(Inpx.Book book, Edition edition, BookAnnotationProvider.Request request)
            throws IOException {
        if (edition.works.size() < 2) return 0;
        Query names = new Query(book, "");
        if (!names.usable()) return 0;
        Object response = request.get(API + "/search-works?onlymatches=1&page=1&q="
                + URLEncoder.encode(names.displayTitle, StandardCharsets.UTF_8.name()));
        if (!(response instanceof JSONArray)) return 0;
        JSONArray list = (JSONArray) response;
        // Don't assert uniqueness if FantLab returned a full page.
        if (list.length() >= 25) return 0;
        long match = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null || !isCollection(item.optString("name_show_im"))
                    || !(names.title.equals(titleKey(item.optString("rusname")))
                    || names.title.equals(titleKey(item.optString("name"))))
                    || !(names.authors.equals(authorKey(item.optString("all_autor_rusname")))
                    || names.authors.equals(authorKey(item.optString("all_autor_name"))))) continue;
            long id = item.optLong("work_id");
            if (id <= 0 || id > 99999999999L) continue;
            if (match != 0 && match != id) return 0;
            match = id;
        }
        return match;
    }

    private static List<Long> editionWorks(JSONArray entries) {
        List<Long> ids = new ArrayList<>();
        if (entries == null || entries.length() > 80) return ids;
        for (int i = 0; i < entries.length(); i++) {
            String entry = entries.optString(i);
            Matcher match = CONTENT_WORK.matcher(entry);
            if (!match.find()) return java.util.Collections.emptyList(); // Unidentified additional material.
            ids.add(Long.parseLong(match.group(1)));
        }
        return ids;
    }

    private static List<Long> workChildren(JSONArray entries) {
        List<Long> ids = new ArrayList<>();
        if (entries == null || entries.length() > 80) return ids;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject row = entries.optJSONObject(i);
            if (row == null || row.optInt("deep", 1) != 1 || row.optLong("work_id") <= 0) {
                return java.util.Collections.emptyList();
            }
            ids.add(row.optLong("work_id"));
        }
        return ids;
    }

    private static String contents(JSONArray lines) {
        if (lines == null) return "";
        Map<String, String> titles = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(lines.length(), 100) && titles.size() < 12; i++) {
            Matcher match = CONTENT_WORK.matcher(lines.optString(i));
            if (match.find()) titles.putIfAbsent(match.group(1), BookAnnotationProvider.cleanText(match.group(2)));
        }
        return String.join(" · ", titles.values());
    }

    private static boolean hasIsbn(JSONArray values, String expected) {
        if (values == null) return false;
        for (int i = 0; i < values.length(); i++) {
            if (expected.equals(BookCovers.isbn(values.optString(i)))) return true;
        }
        return false;
    }

    private static boolean collectionTypes(JSONArray values) {
        if (values == null) return false;
        for (int i = 0; i < values.length(); i++) if (isCollection(values.optString(i))) return true;
        return false;
    }

    private static boolean isCollection(String value) {
        return TYPE.matcher(CatalogDb.normalize(value)).find();
    }

    private static String creatorKey(JSONArray creators) {
        if (creators == null) return "";
        List<String> names = new ArrayList<>();
        for (int i = 0; i < creators.length(); i++) {
            JSONObject row = creators.optJSONObject(i);
            if (row != null && "autor".equals(row.optString("type"))) names.add(row.optString("name"));
        }
        return authorKey(String.join(" ", names));
    }

    private static String titleKey(String value) {
        return CatalogDb.normalize(BookAnnotationProvider.cleanText(value)).replaceFirst(
                "^(?:сборник|антология|омнибус|collection|anthology|omnibus) ", "");
    }

    private static String authorKey(String value) {
        String[] parts = CatalogDb.normalize(ROLE.matcher(value).replaceAll("")).replaceAll("(?iu)\\b(?:и|and)\\b", " ")
                .trim().split(" +");
        Arrays.sort(parts);
        return String.join(" ", parts).toLowerCase(Locale.ROOT);
    }
}
