package ru.knigotor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import ru.knigotor.core.Inpx;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class BookAnnotationProvider {
    private static final String FANTLAB_API = "https://api.fantlab.ru";
    private static final String FANTLAB_SITE = "https://fantlab.ru";
    private static final String OPEN_LIBRARY = "https://openlibrary.org";
    private static final int MAX_BODY_BYTES = 384 * 1024;
    private static final int MAX_TEXT_CHARS = 6_000;
    private static final int MAX_QUERY_CHARS = 512;
    private static final int CONNECT_OR_READ_MILLIS = 2_300;
    private static final int LOOKUP_MILLIS = 5_500;
    private static final Pattern FANTLAB_WORK = Pattern.compile("/work/?([1-9][0-9]{0,11})/?");
    private static final Pattern OPEN_LIBRARY_WORK = Pattern.compile("(?:/works/)?(OL[0-9]{1,13}W)");
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");
    private static final Pattern HTML_LINE = Pattern.compile("(?i)<br\\s*/?>|</(?:p|div|li)\\s*>");
    private static final Pattern HTML_TAG = Pattern.compile("</?[A-Za-z][^<>]*>");
    private static final Pattern BB_LINE = Pattern.compile("(?i)\\[(?:br\\s*/?|/p|/li|/quote)\\]");
    private static final Pattern BB_TAG = Pattern.compile("(?i)\\[/?(?:b|i|u|s|sup|sub|url|color|size|"
            + "quote|list|li|p|center|img|work|autor|edition|user|spoiler)(?:=[^\\[\\]]*)?\\]");
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[([^\\[\\]\\n]+)\\]\\(https?://[^\\s)]+\\)");
    private static final Pattern ENTITY = Pattern.compile("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|[a-zA-Z]{2,8});");
    private static long nextOpenLibraryRequest;

    private BookAnnotationProvider() {
    }

    static final class Result {
        final String text;
        final String source;
        final String url;

        private Result(String text, String source, String url) {
            this.text = text;
            this.source = source;
            this.url = url;
        }
    }

    interface Request {
        Object get(String location) throws IOException;
    }

    static Result lookup(Inpx.Book book, List<String> aliases, String matchedWorkUrl) throws IOException {
        return lookup(book, aliases, Collections.emptyList(), matchedWorkUrl);
    }

    static Result lookup(Inpx.Book book, List<String> titleAliases, List<String> authorAliases,
                         String matchedWorkUrl) throws IOException {
        return lookup(book, titleAliases, authorAliases, matchedWorkUrl, new OnlineRequest());
    }

    static Result lookupCollection(CollectionMetadata metadata) throws IOException {
        return lookupCollection(metadata, metadata::lookup, new OnlineRequest());
    }

    interface CollectionLookup {
        CollectionMetadata.Details get() throws IOException;
    }

    static Result lookupCollection(CollectionMetadata metadata, CollectionLookup primary, Request request)
            throws IOException {
        IOException serviceError = null;
        try {
            CollectionMetadata.Details details = primary.get();
            if (details != null) {
                Result description = result(details.description, "Литрес", metadata.url);
                if (description != null) return description;
            }
        } catch (IOException unavailable) {
            checkInterrupted();
            serviceError = unavailable;
        }
        Object data = request.get(FANTLAB_API + "/edition/" + metadata.fantlabId);
        if (data instanceof JSONObject) {
            JSONObject edition = (JSONObject) data;
            JSONArray isbns = edition.optJSONArray("isbns");
            if (edition.optInt("edition_id") == metadata.fantlabId && isbns != null) {
                for (int i = 0; i < isbns.length(); i++) {
                    if (metadata.isbn.equals(isbns.optString(i).replaceAll("[^0-9]", ""))) {
                        return result(edition.optString("description"), "Фантлаб",
                                FANTLAB_SITE + "/edition" + metadata.fantlabId);
                    }
                }
            }
        }
        if (serviceError != null) throw serviceError;
        return null;
    }

    static Result lookupCollection(Inpx.Book book, String isbn, CollectionMetadata preferred) throws IOException {
        IOException serviceError = null;
        if (preferred != null) {
            try {
                Result known = lookupCollection(preferred);
                if (known != null) return known;
            } catch (IOException unavailable) {
                checkInterrupted();
                serviceError = unavailable;
            }
        }
        EditionMetadata.Edition edition = EditionMetadata.lookup(new EditionMetadata.Query(book, isbn));
        if (edition != null && !edition.description.isEmpty()) {
            return new Result(edition.description, "Фантлаб", edition.url());
        }
        if (serviceError != null) throw serviceError;
        return null;
    }

    /** A verified work-level description, not an assertion about an indexed edition. */
    static Result lookupWorkPreview(Inpx.Book book, List<String> titleAliases,
                                    List<String> authorAliases, String knownWorkUrl) throws IOException {
        return lookupWorkPreview(book, titleAliases, authorAliases, knownWorkUrl, new OnlineRequest());
    }

    static Result lookupWorkPreview(Inpx.Book book, List<String> titleAliases,
                                    List<String> authorAliases, String knownWorkUrl,
                                    Request request) throws IOException {
        checkInterrupted();
        long known = fantlabId(knownWorkUrl);
        if (known <= 0 || titleAliases == null || titleAliases.isEmpty()) return null;
        Names names = new Names(book, titleAliases, authorAliases, false);
        if (names.titles.isEmpty() || names.authors.isEmpty()) return null;
        Result direct = attempt(() -> fantlabWork(known, names, request, true));
        if (direct != null) return direct;

        // Only use the registered original-language title for the secondary search.
        // A translated catalogue title can also denote a multi-work edition.
        String title = latinName(titleAliases, false);
        // Registered aliases place the natural-order original author name last.
        String author = latinName(authorAliases, true);
        if (author.isEmpty()) author = latinName(book.authors, false);
        if (title.isEmpty() || author.isEmpty()) return null;
        Names original = new Names(book, Collections.singletonList(title), authorAliases, false);
        String authorQuery = author;
        return attempt(() -> searchOpenLibrary(original, request, title, authorQuery, true));
    }

    private static String latinName(List<String> values, boolean fromEnd) {
        if (values != null) {
            for (int i = 0; i < values.size(); i++) {
                String value = values.get(fromEnd ? values.size() - i - 1 : i);
                if (value != null && value.length() <= MAX_QUERY_CHARS
                        && hasScript(value, Character.UnicodeScript.LATIN)
                        && !hasScript(value, Character.UnicodeScript.CYRILLIC)) return value.trim();
            }
        }
        return "";
    }

    static Result lookup(Inpx.Book book, List<String> aliases, String matchedWorkUrl, Request request)
            throws IOException {
        return lookup(book, aliases, Collections.emptyList(), matchedWorkUrl, request);
    }

    static Result lookup(Inpx.Book book, List<String> titleAliases, List<String> authorAliases,
                         String matchedWorkUrl, Request request) throws IOException {
        checkInterrupted();
        Names names = new Names(book, titleAliases, authorAliases);
        if (names.titles.isEmpty() || names.authors.isEmpty() || names.queries.isEmpty()) return null;

        long known = fantlabId(matchedWorkUrl);
        if (known > 0) {
            Result direct = attempt(() -> fantlabWork(known, names, request));
            if (direct != null) return direct;
        }
        Result fantlab = attempt(() -> searchFantlab(names, known, request));
        if (fantlab != null) return fantlab;
        return allowsOpenLibrary(book) ? attempt(() -> searchOpenLibrary(names, request)) : null;
    }

    private static Result searchFantlab(Names names, long previous, Request request) throws IOException {
        for (String query : names.fantlabQueries()) {
            Object data = request.get(FANTLAB_API + "/search-works?onlymatches=1&page=1&q="
                    + encode(query));
            JSONArray matches = data instanceof JSONArray ? (JSONArray) data
                    : data instanceof JSONObject ? ((JSONObject) data).optJSONArray("matches") : null;
            long match = uniqueFantlabMatch(matches, names);
            if (match < 0) return null;
            if (match > 0) return match == previous ? null : fantlabWork(match, names, request);
        }
        return null;
    }

    private static long uniqueFantlabMatch(JSONArray hits, Names names) {
        if (hits == null) return 0;
        long found = 0;
        for (int index = 0; index < hits.length(); index++) {
            JSONObject hit = hits.optJSONObject(index);
            if (hit == null || isSeries(hit.optString("name_show_im"))
                    || !names.matchesTitle(hit.optString("rusname"), hit.optString("name"))
                    && !names.matchesTitles(alternateTitles(hit.opt("altname")))) {
                continue;
            }
            if (!names.matchesAuthors(splitAuthors(hit.optString("all_autor_rusname")))
                    && !names.matchesAuthors(splitAuthors(hit.optString("all_autor_name")))) continue;
            long id = hit.optLong("work_id", 0);
            if (id <= 0) continue;
            if (found > 0 && found != id) return -1;
            found = id;
        }
        return found;
    }

    private static Result fantlabWork(long id, Names names, Request request) throws IOException {
        return fantlabWork(id, names, request, false);
    }

    private static Result fantlabWork(long id, Names names, Request request, boolean preview) throws IOException {
        Object data = request.get(FANTLAB_API + "/work/" + id);
        if (!(data instanceof JSONObject)) return null;
        JSONObject work = (JSONObject) data;
        if (work.optLong("work_id", 0) != id || isSeries(work.optString("work_type"))
                || isSeries(work.optString("work_type_name"))
                || (preview && (isCollection(work.optString("work_type"))
                || isCollection(work.optString("work_type_name"))))
                || (!names.matchesTitle(work.optString("work_name"), work.optString("work_name_orig"))
                && !names.matchesTitles(alternateTitles(work.opt("work_name_alts"))))) {
            return null;
        }
        JSONArray authors = work.optJSONArray("authors");
        if (authors == null) return null;
        List<String> localized = new ArrayList<>();
        List<String> original = new ArrayList<>();
        for (int index = 0; index < authors.length(); index++) {
            JSONObject author = authors.optJSONObject(index);
            if (author == null) continue;
            String role = string(author, "role");
            if (role.isEmpty()) role = string(author, "type");
            if (!role.isEmpty() && !"autor".equals(role) && !"author".equals(role)) continue;
            String name = string(author, "name");
            String nameOrig = string(author, "name_orig");
            localized.add(name.isEmpty() ? nameOrig : name);
            original.add(nameOrig.isEmpty() ? name : nameOrig);
        }
        if (!names.matchesAuthors(localized) && !names.matchesAuthors(original)) return null;
        return result(string(work, "work_description"), "Фантлаб", FANTLAB_SITE + "/work" + id);
    }

    private static Result searchOpenLibrary(Names names, Request request) throws IOException {
        return searchOpenLibrary(names, request, names.queries.iterator().next(), names.authorQuery, false);
    }

    private static Result searchOpenLibrary(Names names, Request request, String title, String author,
                                            boolean preview) throws IOException {
        Object data = request.get(OPEN_LIBRARY + "/search.json?limit=12&fields=key,title,alternative_title,author_name"
                + "&title=" + encode(title) + "&author=" + encode(author));
        JSONArray hits = data instanceof JSONObject ? ((JSONObject) data).optJSONArray("docs") : null;
        if (hits == null) return null;
        String found = null;
        for (int index = 0; index < hits.length(); index++) {
            JSONObject item = hits.optJSONObject(index);
            if (item == null) continue;
            Matcher key = OPEN_LIBRARY_WORK.matcher(item.optString("key"));
            if (!key.matches()
                    || (!names.matchesTitle(item.optString("title"))
                    && (preview || !names.matchesTitles(strings(item.optJSONArray("alternative_title")))))
                    || !names.matchesAuthors(strings(item.optJSONArray("author_name")))) continue;
            String path = "/works/" + key.group(1);
            if (found != null && !found.equals(path)) return null;
            found = path;
        }
        if (found == null) return null;
        Object detail = request.get(OPEN_LIBRARY + found + ".json");
        if (!(detail instanceof JSONObject)) return null;
        JSONObject work = (JSONObject) detail;
        if (!found.equals(work.optString("key"))) return null;
        if (preview && !names.matchesTitle(work.optString("title"))) return null;
        Object description = work.opt("description");
        String text = description instanceof String ? (String) description : description instanceof JSONObject
                ? string((JSONObject) description, "value") : "";
        return result(text, "Open Library", OPEN_LIBRARY + found);
    }

    private static boolean allowsOpenLibrary(Inpx.Book book) {
        String language = normalize(book.language);
        if (!language.isEmpty() && !language.equals("und")) {
            return language.equals("eng") || language.equals("en") || language.startsWith("en ");
        }
        return hasScript(book.title, Character.UnicodeScript.LATIN)
                && !hasScript(book.title, Character.UnicodeScript.CYRILLIC)
                && !hasScript(book.author, Character.UnicodeScript.CYRILLIC);
    }

    private static boolean hasScript(String text, Character.UnicodeScript script) {
        return text != null && text.codePoints().anyMatch(point -> Character.UnicodeScript.of(point) == script);
    }

    private static long fantlabId(String location) {
        if (location == null || location.isEmpty()) return 0;
        try {
            URI uri = URI.create(location);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null
                    || uri.getHost() == null || (uri.getPort() != -1 && uri.getPort() != 443)) return 0;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!host.equals("fantlab.ru") && !host.equals("www.fantlab.ru") && !host.equals("api.fantlab.ru")) return 0;
            Matcher path = FANTLAB_WORK.matcher(uri.getPath());
            return path.matches() ? Long.parseLong(path.group(1)) : 0;
        } catch (IllegalArgumentException invalid) {
            return 0;
        }
    }

    private static boolean isSeries(String type) {
        String normalized = normalize(type);
        return normalized.equals("серия") || normalized.equals("книжная серия") || normalized.equals("series")
                || normalized.equals("цикл") || normalized.endsWith(" цикл") || normalized.equals("подцикл")
                || normalized.equals("cycle");
    }

    private static boolean isCollection(String type) {
        String normalized = normalize(type);
        return normalized.equals("сборник") || normalized.startsWith("сборник ")
                || normalized.endsWith(" сборник")
                || normalized.equals("антология") || normalized.equals("collection")
                || normalized.startsWith("collection ") || normalized.endsWith(" collection")
                || normalized.equals("anthology");
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }

    private static List<String> splitAuthors(String value) {
        return value == null ? Collections.emptyList() : Arrays.asList(value.split("[,;]+"));
    }

    private static List<String> alternateTitles(Object value) {
        if (value instanceof JSONArray) return strings((JSONArray) value);
        return value instanceof String ? Arrays.asList(((String) value).split(";")) : Collections.emptyList();
    }

    private static List<String> strings(JSONArray data) {
        if (data == null) return Collections.emptyList();
        List<String> result = new ArrayList<>(data.length());
        for (int index = 0; index < data.length(); index++) {
            Object item = data.opt(index);
            if (item instanceof String) result.add((String) item);
        }
        return result;
    }

    private static String string(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String ? (String) value : "";
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('ё', 'е');
        return SEPARATORS.matcher(normalized).replaceAll(" ").trim();
    }

    private static Result result(String raw, String source, String url) {
        String clean = cleanText(raw);
        return clean.isEmpty() ? null : new Result(clean, source, url);
    }

    static String cleanText(String raw) {
        String plain = HTML_LINE.matcher(raw).replaceAll("\n");
        plain = HTML_TAG.matcher(plain).replaceAll("");
        plain = BB_LINE.matcher(plain).replaceAll("\n");
        plain = BB_TAG.matcher(plain).replaceAll("");
        plain = MARKDOWN_LINK.matcher(plain).replaceAll("$1");
        Matcher entities = ENTITY.matcher(plain);
        StringBuffer decoded = new StringBuffer();
        while (entities.find()) {
            entities.appendReplacement(decoded, Matcher.quoteReplacement(decodeEntity(entities.group(1), entities.group())));
        }
        entities.appendTail(decoded);
        String result = decoded.toString().replace("\r\n", "\n").replace('\r', '\n').replace('\u00a0', ' ')
                .replaceAll("[\\t ]+", " ").replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        if (result.length() <= MAX_TEXT_CHARS) return result;
        int boundary = result.lastIndexOf(' ', MAX_TEXT_CHARS);
        if (boundary < MAX_TEXT_CHARS - 64) {
            boundary = MAX_TEXT_CHARS;
            if (Character.isHighSurrogate(result.charAt(boundary - 1))) boundary--;
        }
        return result.substring(0, boundary).trim() + "…";
    }

    private static String decodeEntity(String entity, String original) {
        switch (entity) {
            case "amp": return "&";
            case "lt": return "<";
            case "gt": return ">";
            case "quot": return "\"";
            case "apos": return "'";
            case "laquo": return "«";
            case "raquo": return "»";
            case "mdash": return "—";
            case "ndash": return "–";
            case "hellip": return "…";
            case "nbsp": return " ";
            default: break;
        }
        if (entity.charAt(0) == '#') {
            boolean hexadecimal = entity.startsWith("#x");
            int code = Integer.parseInt(entity.substring(hexadecimal ? 2 : 1), hexadecimal ? 16 : 10);
            if (Character.isValidCodePoint(code) && !Character.isISOControl(code)
                    && (code < 0xd800 || code > 0xdfff)) {
                return new String(Character.toChars(code));
            }
        }
        return original;
    }

    private interface Lookup {
        Result run() throws IOException;
    }

    private static Result attempt(Lookup lookup) throws IOException {
        try {
            return lookup.run();
        } catch (IOException unavailable) {
            checkInterrupted();
            return null;
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Поиск аннотации отменён.");
    }

    private static final class Names {
        final Set<String> titles = new LinkedHashSet<>();
        final Set<String> queries = new LinkedHashSet<>();
        final List<String> authors;
        final List<String> authorAliases;
        final String authorQuery;

        Names(Inpx.Book book, List<String> titleAliases, List<String> authorAliases) {
            this(book, titleAliases, authorAliases, true);
        }

        Names(Inpx.Book book, List<String> titleAliases, List<String> authorAliases, boolean useIndexedTitle) {
            authors = book.authors;
            this.authorAliases = authors.size() == 1 && authorAliases != null
                    ? authorAliases : Collections.emptyList();
            authorQuery = String.join(" ", authors);
            if (useIndexedTitle) addTitle(book.title);
            if (titleAliases != null) {
                for (String alias : titleAliases) addTitle(alias);
            }
        }

        private void addTitle(String title) {
            String normalized = normalize(title);
            if (normalized.isEmpty() || !titles.add(normalized)) return;
            if (queries.size() < 2 && title.length() <= MAX_QUERY_CHARS) queries.add(title.trim());
        }

        Set<String> fantlabQueries() {
            Set<String> search = new LinkedHashSet<>();
            for (String title : queries) {
                if (!authorQuery.isEmpty() && title.length() + authorQuery.length() < MAX_QUERY_CHARS) {
                    search.add(title + " " + authorQuery);
                }
                search.add(title);
            }
            return search;
        }

        boolean matchesTitle(String... values) {
            return matchesTitles(Arrays.asList(values));
        }

        boolean matchesTitles(List<String> values) {
            for (String value : values) {
                if (titles.contains(normalize(value))) return true;
            }
            return false;
        }

        boolean matchesAuthors(List<String> names) {
            if (MetadataNames.sameAuthors(authors, names)) return true;
            for (String alias : authorAliases) {
                if (MetadataNames.sameAuthors(Collections.singletonList(alias), names)) return true;
            }
            return false;
        }
    }

    static final class OnlineRequest implements Request {
        private final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LOOKUP_MILLIS);

        @Override public Object get(String location) throws IOException {
            checkInterrupted();
            if (location.startsWith(OPEN_LIBRARY + "/")) awaitOpenLibrary();
            HttpURLConnection connection = (HttpURLConnection) URI.create(location).toURL().openConnection();
            int timeout = timeoutMillis();
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "KnigoTorrent (Android)");
            try {
                int status = connection.getResponseCode();
                checkInterrupted();
                if (status == HttpURLConnection.HTTP_NOT_FOUND) return null;
                if (status != HttpURLConnection.HTTP_OK || connection.getContentLengthLong() > MAX_BODY_BYTES) {
                    throw new IOException("Сервис аннотаций недоступен.");
                }
                try (InputStream input = connection.getInputStream();
                     ByteArrayOutputStream body = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8 * 1024];
                    for (int count; (count = input.read(buffer)) != -1; ) {
                        timeoutMillis();
                        checkInterrupted();
                        if (count > MAX_BODY_BYTES - body.size()) throw new IOException("Аннотация превышает лимит.");
                        body.write(buffer, 0, count);
                    }
                    return new JSONTokener(new String(body.toByteArray(), StandardCharsets.UTF_8)).nextValue();
                }
            } catch (JSONException invalid) {
                throw new IOException("Некорректный ответ сервиса аннотаций.", invalid);
            } finally {
                connection.disconnect();
            }
        }

        private int timeoutMillis() throws IOException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Сервис аннотаций не ответил вовремя.");
            return (int) Math.max(1, Math.min(CONNECT_OR_READ_MILLIS, TimeUnit.NANOSECONDS.toMillis(remaining)));
        }

        private void awaitOpenLibrary() throws IOException {
            while (true) {
                long wait;
                synchronized (BookAnnotationProvider.class) {
                    long now = System.nanoTime();
                    wait = nextOpenLibraryRequest == 0 ? 0 : nextOpenLibraryRequest - now;
                    if (wait <= 0) {
                        timeoutMillis();
                        nextOpenLibraryRequest = now + TimeUnit.SECONDS.toNanos(1);
                        return;
                    }
                }
                if (wait >= deadline - System.nanoTime()) {
                    throw new IOException("Сервис аннотаций не ответил вовремя.");
                }
                try {
                    TimeUnit.NANOSECONDS.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    checkInterrupted();
                }
            }
        }

    }
}
