package ru.knigotor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RatingsProvider {
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");
    private static final Pattern ISBN_SEPARATORS = Pattern.compile("[\\p{Pd}\\s]+");
    private static final Pattern OPEN_LIBRARY_WORK = Pattern.compile("(?:/works/)?(OL[0-9]{1,13}W)");
    private static final Pattern FANTLAB_WORK_URL = Pattern.compile("https://fantlab\\.ru/work([0-9]{1,12})");
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final long LOOKUP_TIMEOUT = TimeUnit.SECONDS.toNanos(13);
    private static final long FANTLAB_TIMEOUT = TimeUnit.SECONDS.toNanos(9);
    private static final Service FANTLAB = new Service("Фантлаб", 1500);
    private static final Service OPEN_LIBRARY = new Service("Open Library", 1500);

    static final class Result {
        final double score;
        final long votes;
        final String provider;
        final String url;

        Result(double score, long votes, String provider, String url) {
            this.score = score;
            this.votes = votes;
            this.provider = provider;
            this.url = url;
        }
    }

    private RatingsProvider() {
    }

    interface Connection {
        URLConnection open(URL url) throws IOException;
    }

    static Result lookup(String title, String author) throws IOException {
        return lookup(title, author, null);
    }

    static Result lookup(String title, String author, String isbn) throws IOException {
        return lookup(title, author, isbn, Collections.emptyList(), Collections.emptyList(), null);
    }

    static Result lookup(String title, String author, String isbn, List<String> titleAliases) throws IOException {
        return lookup(title, author, isbn, titleAliases, Collections.emptyList(), null);
    }

    static Result lookup(String title, String author, String isbn, List<String> titleAliases,
                         List<String> authorAliases) throws IOException {
        return lookup(title, author, isbn, titleAliases, authorAliases, null);
    }

    static Result lookup(String title, String author, String isbn, List<String> titleAliases,
                         List<String> authorAliases, String fantlabWorkUrl) throws IOException {
        return lookup(title, author, isbn, titleAliases, authorAliases, fantlabWorkUrl, null);
    }

    static Result lookup(String title, String author, String isbn, List<String> titleAliases,
                         List<String> authorAliases, String fantlabWorkUrl, Connection opener) throws IOException {
        checkInterrupted();
        Search search = new Search(title, author, isbn, titleAliases, authorAliases);
        if (search.titles.isEmpty() || (search.authorKeys.isEmpty() && search.isbn.isEmpty())) return null;
        long started = System.nanoTime();
        long deadline = started + LOOKUP_TIMEOUT;
        IOException fantlabError = null;
        if (!search.authorKeys.isEmpty()) {
            try {
                Result result = findFantlab(search, fantlabWorkUrl, started + FANTLAB_TIMEOUT, opener);
                if (result != null) return result;
            } catch (IOException unavailable) {
                checkInterrupted();
                fantlabError = unavailable;
            }
        }

        Result result = findOpenLibrary(search, deadline, opener);
        if (result == null && fantlabError != null) throw fantlabError;
        return result;
    }

    private static final class Search {
        final String title;
        final String author;
        final String isbn;
        final Map<String, String> titles;
        final Map<List<String>, String> authorKeys = new LinkedHashMap<>();

        Search(String title, String author, String isbn, List<String> titleAliases, List<String> authorAliases) {
            this.title = title == null ? "" : title.trim();
            this.author = author == null ? "" : author.trim();
            this.isbn = canonicalIsbn(isbn);
            titles = new LinkedHashMap<>();
            if (titleAliases != null) {
                for (String hint : titleAliases) addTitle(hint);
            }
            addTitle(this.title);
            List<String> authors = authorKeys(splitAuthors(this.author));
            if (!authors.isEmpty()) authorKeys.put(authors, this.author);
            if (authors.size() == 1 && authorAliases != null) {
                for (String hint : authorAliases) {
                    List<String> keys = authorKeys(splitAuthors(hint));
                    if (keys.size() == 1) authorKeys.putIfAbsent(keys, hint);
                }
            }
        }

        private void addTitle(String text) {
            String key = normalize(text);
            if (!key.isEmpty()) titles.putIfAbsent(key, text.trim());
        }

        boolean matchesTitle(String text) {
            return titles.containsKey(normalize(text));
        }

        boolean matchesAnyTitle(List<String> alternatives) {
            for (String alternative : alternatives) {
                if (matchesTitle(alternative)) return true;
            }
            return false;
        }

        boolean matchesAuthors(List<String> names) {
            if (authorKeys.containsKey(authorKeys(names))) return true;
            for (String expected : authorKeys.values()) {
                if (MetadataNames.sameAuthors(splitAuthors(expected), names)) return true;
            }
            return false;
        }

        String preferredTitle(boolean latin) {
            for (String alternative : titles.values()) {
                if (cyrillic(alternative) != latin) return alternative;
            }
            return title.isEmpty() ? titles.values().iterator().next() : title;
        }

        String preferredAuthor(String localizedTitle) {
            boolean localized = cyrillic(localizedTitle);
            for (String alt : authorKeys.values()) {
                if (cyrillic(alt) == localized) return alt;
            }
            return author;
        }
    }

    private static Result findFantlab(Search search, String workUrl, long deadline, Connection opener)
            throws IOException {
        Matcher known = FANTLAB_WORK_URL.matcher(workUrl == null ? "" : workUrl);
        if (!known.matches()) return findFantlab(search, deadline, opener);
        try {
            return findFantlabWork(known.group(1), search, deadline, opener);
        } catch (IOException unconfirmed) {
            checkInterrupted();
            Result result = findFantlab(search, deadline, opener);
            if (result != null) return result;
            throw unconfirmed;
        }
    }

    private static Result findFantlab(Search search, long deadline, Connection opener) throws IOException {
        String title = search.preferredTitle(!cyrillic(search.title));
        Result result = matchFantlab(fantlabSearch(title + " " + search.preferredAuthor(title), deadline, opener), search);
        if (result != null) return result;
        // Full spellings can remove the correct work when the service indexes the author's initials.
        result = matchFantlab(fantlabSearch(title, deadline, opener), search);
        if (result != null) return result;
        String primary = search.title;
        if (!primary.isEmpty() && !normalize(primary).equals(normalize(title))) {
            return matchFantlab(fantlabSearch(primary, deadline, opener), search);
        }
        return null;
    }

    private static JSONArray fantlabSearch(String query, long deadline, Connection opener) throws IOException {
        Object data = FANTLAB.get("https://api.fantlab.ru/search-works?onlymatches=1&page=1&q="
                + encode(query.trim()), deadline, opener);
        if (!(data instanceof JSONArray)) throw FANTLAB.invalidResponse();
        return (JSONArray) data;
    }

    private static Result matchFantlab(JSONArray records, Search search) throws IOException {
        Result result = null;
        long identity = 0;
        for (int index = 0; index < records.length(); index++) {
            JSONObject work = records.optJSONObject(index);
            if (work == null || isSeries(work.optString("name_show_im"))
                    || !(search.matchesTitle(work.optString("rusname"))
                    || search.matchesTitle(work.optString("name"))
                    || search.matchesAnyTitle(Arrays.asList(work.optString("altname").split(";"))))) continue;
            if (!search.matchesAuthors(splitAuthors(work.optString("all_autor_rusname")))
                    && !search.matchesAuthors(splitAuthors(work.optString("all_autor_name")))) continue;

            long id = work.optLong("work_id", 0);
            if (id <= 0) throw FANTLAB.invalidResponse();
            if (identity != 0 && identity != id) return null;
            identity = id;
            long votes = work.optLong("markcount", 0);
            if (votes > 0) {
                double score = firstValid(10, number(work, "midmark_by_weight"), number(work, "midmark"));
                if (!validScore(score, 10)) throw FANTLAB.invalidResponse();
                result = fantlabResult(score, votes, id);
            }
        }
        return result;
    }

    private static Result findFantlabWork(String id, Search search, long deadline, Connection opener) throws IOException {
        Object data = FANTLAB.get("https://api.fantlab.ru/work/" + id, deadline, opener);
        if (!(data instanceof JSONObject)) throw FANTLAB.invalidResponse();
        JSONObject work = (JSONObject) data;
        long workId = work.optLong("work_id", 0);
        if (workId != Long.parseLong(id) || isSeries(work.optString("work_type"))
                || isSeries(work.optString("work_type_name"))
                || !(search.matchesTitle(work.optString("work_name"))
                || search.matchesTitle(work.optString("work_name_orig"))
                || search.matchesAnyTitle(strings(work.optJSONArray("work_name_alts"))))) {
            throw FANTLAB.invalidResponse();
        }
        JSONArray authors = work.optJSONArray("authors");
        List<String> names = new ArrayList<>();
        List<String> originals = new ArrayList<>();
        if (authors != null) {
            for (int index = 0; index < authors.length(); index++) {
                JSONObject author = authors.optJSONObject(index);
                if (author == null) continue;
                String role = author.optString("role");
                if (!role.isEmpty() && !role.equals("autor")) continue;
                String name = author.optString("name");
                String original = author.optString("name_orig");
                names.add(name);
                originals.add(original.isEmpty() ? name : original);
            }
        }
        if (!search.matchesAuthors(names) && !search.matchesAuthors(originals)) throw FANTLAB.invalidResponse();
        JSONObject rating = work.optJSONObject("rating");
        long votes = work.optLong("val_voters", rating == null ? 0 : rating.optLong("voters", 0));
        if (votes <= 0) return null;
        double score = firstValid(10, rating == null ? Double.NaN : number(rating, "rating"),
                number(work, "val_midmark_by_weight"), number(work, "val_midmark"));
        if (!validScore(score, 10)) throw FANTLAB.invalidResponse();
        return fantlabResult(score, votes, workId);
    }

    private static Result fantlabResult(double score, long votes, long id) {
        return new Result(score, votes, FANTLAB.name, "https://fantlab.ru/work" + id);
    }

    private static Result findOpenLibrary(Search search, long deadline, Connection opener) throws IOException {
        String fields = "key,title,alternative_title,author_name,first_publish_year,ratings_average,ratings_count";
        String query;
        if (search.isbn.isEmpty()) {
            String title = search.preferredTitle(true);
            query = "title=" + encode(title) + "&author=" + encode(search.preferredAuthor(title));
        } else {
            fields += ",isbn,editions,editions.title";
            query = "isbn=" + encode(search.isbn);
        }
        Object data = OPEN_LIBRARY.get("https://openlibrary.org/search.json?limit=16&fields="
                + encode(fields) + "&" + query, deadline, opener);
        if (!(data instanceof JSONObject)) throw OPEN_LIBRARY.invalidResponse();
        JSONArray docs = ((JSONObject) data).optJSONArray("docs");
        if (docs == null) throw OPEN_LIBRARY.invalidResponse();

        Map<String, OpenMatch> matches = new LinkedHashMap<>();
        int confidence = 0;
        for (int index = 0; index < docs.length(); index++) {
            JSONObject work = docs.optJSONObject(index);
            if (work == null) continue;
            Matcher key = OPEN_LIBRARY_WORK.matcher(work.optString("key"));
            if (!key.matches()) continue;
            String workPath = "/works/" + key.group(1);
            List<String> names = strings(work.optJSONArray("author_name"));
            boolean authorsMatch = search.matchesAuthors(names);
            boolean titleMatches = search.matchesTitle(work.optString("title"));
            boolean altMatches = search.matchesAnyTitle(strings(work.optJSONArray("alternative_title")));
            int quality;
            if (search.isbn.isEmpty()) {
                if (!authorsMatch || (!titleMatches && !altMatches)) continue;
                quality = titleMatches ? 2 : 1;
            } else if (!containsIsbn(work.optJSONArray("isbn"), search.isbn)
                    || (!titleMatches && !altMatches && !hasEditionTitle(work.optJSONObject("editions"), search))) {
                continue;
            } else {
                quality = 3;
            }

            if (quality < confidence) continue;
            if (quality > confidence) {
                matches.clear();
                confidence = quality;
            }
            long votes = work.optLong("ratings_count", 0);
            double score = number(work, "ratings_average");
            Result rating = null;
            if (votes > 0) {
                if (!validScore(score, 5)) throw OPEN_LIBRARY.invalidResponse();
                rating = new Result(score * 2, votes, OPEN_LIBRARY.name, "https://openlibrary.org" + workPath);
            }
            matches.put(workPath, new OpenMatch(work.optInt("first_publish_year", 0),
                    normalize(work.optString("title")), rating));
        }
        return confidentOpenMatch(matches);
    }

    private static final class OpenMatch {
        final int year;
        final String title;
        final Result rating;

        OpenMatch(int year, String title, Result rating) {
            this.year = year;
            this.title = title;
            this.rating = rating;
        }
    }

    private static Result confidentOpenMatch(Map<String, OpenMatch> matches) {
        OpenMatch rated = null;
        for (OpenMatch match : matches.values()) {
            if (match.rating == null) continue;
            if (rated != null) return null;
            rated = match;
        }
        if (rated == null || matches.size() == 1) return rated == null ? null : rated.rating;
        // Open Library sometimes has an unrated duplicate of the same work. Require
        // independent agreement on its primary title and publication year before ignoring it.
        for (OpenMatch other : matches.values()) {
            if (other != rated && (rated.year <= 0 || rated.year != other.year || !rated.title.equals(other.title))) {
                return null;
            }
        }
        return rated.rating;
    }

    private static boolean cyrillic(String value) {
        for (int index = 0; index < value.length();) {
            int character = value.codePointAt(index);
            if (Character.UnicodeScript.of(character) == Character.UnicodeScript.CYRILLIC) return true;
            index += Character.charCount(character);
        }
        return false;
    }

    private static double number(JSONObject object, String name) {
        JSONArray numbers = object.optJSONArray(name);
        return numbers == null ? object.optDouble(name, Double.NaN) : numbers.optDouble(0);
    }

    private static double firstValid(double maximum, double... values) {
        for (double value : values) {
            if (validScore(value, maximum)) return value;
        }
        return Double.NaN;
    }

    private static boolean validScore(double value, double maximum) {
        return Double.isFinite(value) && value > 0 && value <= maximum;
    }

    private static boolean isSeries(String kind) {
        String key = normalize(kind);
        return key.equals("цикл") || key.equals("подцикл") || key.equals("межавторский цикл")
                || key.equals("серия") || key.equals("книжная серия") || key.equals("saga") || key.equals("series");
    }

    private static boolean hasEditionTitle(JSONObject editions, Search search) {
        JSONArray docs = editions == null ? null : editions.optJSONArray("docs");
        if (docs == null) return false;
        for (int index = 0; index < docs.length(); index++) {
            JSONObject edition = docs.optJSONObject(index);
            if (edition != null && search.matchesTitle(edition.optString("title"))) return true;
        }
        return false;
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

    private static List<String> authorKeys(List<String> values) {
        Set<String> distinct = new LinkedHashSet<>();
        for (String name : values) {
            String normalized = normalize(name);
            if (normalized.isEmpty()) continue;
            String[] words = normalized.split(" ");
            Arrays.sort(words);
            distinct.add(String.join(" ", words));
        }
        List<String> keys = new ArrayList<>(distinct);
        Collections.sort(keys);
        return keys;
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String lower = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('ё', 'е');
        return SEPARATORS.matcher(lower).replaceAll(" ").trim();
    }

    private static boolean containsIsbn(JSONArray values, String isbn) {
        for (String value : strings(values)) {
            if (isbn.equals(canonicalIsbn(value))) return true;
        }
        return false;
    }

    private static String canonicalIsbn(String value) {
        if (value == null) return "";
        String digits = ISBN_SEPARATORS.matcher(value).replaceAll("").toUpperCase(Locale.ROOT);
        if (digits.matches("[0-9]{9}[0-9X]")) {
            int checksum = 0;
            for (int index = 0; index < 10; index++) {
                char character = digits.charAt(index);
                checksum += (10 - index) * (character == 'X' ? 10 : character - '0');
            }
            if (checksum % 11 != 0) return "";
            String firstTwelve = "978" + digits.substring(0, 9);
            return firstTwelve + isbn13CheckDigit(firstTwelve);
        }
        if (!digits.matches("97[89][0-9]{10}") || isbn13CheckDigit(digits) != digits.charAt(12) - '0') {
            return "";
        }
        return digits;
    }

    private static int isbn13CheckDigit(String digits) {
        int weightedSum = 0;
        for (int index = 0; index < 12; index++) {
            weightedSum += (index % 2 == 0 ? 1 : 3) * (digits.charAt(index) - '0');
        }
        return (10 - weightedSum % 10) % 10;
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Поиск оценок отменён");
    }

    private static final class Service {
        final String name;
        private final long requestInterval;
        private long nextRequest;

        Service(String name, long requestMillis) {
            this.name = name;
            requestInterval = TimeUnit.MILLISECONDS.toNanos(requestMillis);
        }

        Object get(String location, long deadline, Connection opener) throws IOException {
            awaitRequestSlot(deadline);
            URL address = URI.create(location).toURL();
            HttpURLConnection connection = (HttpURLConnection) (opener == null
                    ? address.openConnection() : opener.open(address));
            connection.setConnectTimeout(timeout(deadline, 3500));
            connection.setReadTimeout(timeout(deadline, 4000));
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "KnigoTorrent (Android)");
            try {
                int status = connection.getResponseCode();
                checkInterrupted();
                if (status == HttpURLConnection.HTTP_OK) return readJson(connection, deadline);
                if (status == 429 || status == 503) {
                    postpone(delayMillis(connection.getHeaderField("Retry-After"), status == 429 ? 60000 : 1500));
                }
                throw new IOException(name + " временно недоступен. HTTP " + status);
            } catch (SocketTimeoutException expired) {
                throw tooSlow();
            } finally {
                connection.disconnect();
            }
        }

        private Object readJson(HttpURLConnection connection, long deadline) throws IOException {
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream body = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                while (true) {
                    checkInterrupted();
                    timeout(deadline, 4000);
                    int count = input.read(buffer);
                    if (count == -1) break;
                    if (body.size() > MAX_RESPONSE_BYTES - count) throw invalidResponse();
                    body.write(buffer, 0, count);
                }
                return new JSONTokener(new String(body.toByteArray(), StandardCharsets.UTF_8)).nextValue();
            } catch (JSONException malformed) {
                throw new IOException(name + " вернул некорректный ответ", malformed);
            }
        }

        private void awaitRequestSlot(long deadline) throws IOException {
            while (true) {
                checkInterrupted();
                timeout(deadline, 4000);
                long wait;
                synchronized (this) {
                    long now = System.nanoTime();
                    wait = nextRequest == 0 ? 0 : nextRequest - now;
                    if (wait <= 0) {
                        nextRequest = now + requestInterval;
                        return;
                    }
                }
                if (wait > TimeUnit.SECONDS.toNanos(4) || wait >= deadline - System.nanoTime()) {
                    throw new IOException(name + " просит повторить поиск оценок позже");
                }
                try {
                    TimeUnit.NANOSECONDS.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    checkInterrupted();
                }
            }
        }

        private synchronized void postpone(long millis) {
            long now = System.nanoTime();
            long cooldown = TimeUnit.MILLISECONDS.toNanos(Math.max(0, Math.min(millis, TimeUnit.DAYS.toMillis(7))));
            if (nextRequest - now < cooldown) nextRequest = now + cooldown;
        }

        private IOException invalidResponse() {
            return new IOException(name + " вернул некорректный ответ");
        }

        private int timeout(long deadline, int limitMillis) throws IOException {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw tooSlow();
            return (int) Math.max(1, Math.min(limitMillis, TimeUnit.NANOSECONDS.toMillis(left)));
        }

        private IOException tooSlow() {
            return new IOException(name + " не ответил вовремя. Попробуйте позже.");
        }
    }

    private static long delayMillis(String value, long fallback) {
        if (value == null) return fallback;
        try {
            return TimeUnit.SECONDS.toMillis(Long.parseLong(value.trim()));
        } catch (NumberFormatException notSeconds) {
            try {
                return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli() - System.currentTimeMillis();
            } catch (DateTimeParseException invalidDate) {
                return fallback;
            }
        }
    }
}
