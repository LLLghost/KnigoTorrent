package ru.knigotor;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ru.knigotor.core.SeriesOrder;
import ru.knigotor.core.TorrentRanges;

/** Provider references keyed by confirmed contents, never by a shared display title. */
final class CollectionMetadata {
    static final String LITRES = "litres";
    private static final int MAX_BYTES = 640 * 1024;
    private static final Pattern STRUCTURED = Pattern.compile(
            "<script\\b[^>]*\\btype\\s*=\\s*['\"]application/ld\\+json['\"][^>]*>(.*?)</script\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final CollectionMetadata FIRST = new CollectionMetadata(253933, "9785041052386",
            "dnevniki-killerbota-kniga-1-otkaz-vseh-sistem-kniga-2-iskusstv-43640738");
    private static final CollectionMetadata SECOND = new CollectionMetadata(292244, "9785041137878",
            "dnevniki-killerbota-kniga-3-nestandartnyy-protokol-kniga-4-str-62505101");
    private static final CollectionMetadata FULL = new CollectionMetadata(372253, "9785041758325", "");
    private static final CollectionMetadata SEVENTH = new CollectionMetadata(414681, "9785042036224", "");

    final int fantlabId;
    final String isbn;
    final String url;
    private volatile Details cached;
    private volatile long freshUntil;

    private CollectionMetadata(int fantlabId, String isbn, String slug) {
        this.fantlabId = fantlabId;
        this.isbn = isbn;
        url = slug.isEmpty() ? "" : "https://www.litres.ru/book/marta-uells/" + slug + "/";
    }

    static CollectionMetadata forEdition(SeriesOrder.CollectionEdition edition) {
        if (edition == null) return null;
        switch (edition.key) {
            case "murderbot-ru-1-2": return FIRST;
            case "murderbot-ru-3-4": return SECOND;
            case "murderbot-ru-1-6": return FULL;
            case "murderbot-ru-7-stories": return SEVENTH;
            default: return null;
        }
    }

    boolean hasRatingSource() {
        return !url.isEmpty();
    }

    Details lookup() throws IOException {
        if (url.isEmpty()) return null;
        TorrentRanges.checkInterrupted();
        if (System.nanoTime() < freshUntil) return cached;
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(2500);
        connection.setReadTimeout(3000);
        connection.setRequestProperty("Accept", "text/html");
        connection.setRequestProperty("User-Agent", "Booktor (Android)");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        try {
            int status = connection.getResponseCode();
            if (status != 200 || connection.getContentLengthLong() > MAX_BYTES) {
                throw new IOException("Edition metadata unavailable");
            }
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[8192];
                for (int count; (count = input.read(chunk)) != -1; ) {
                    TorrentRanges.checkInterrupted();
                    if (System.nanoTime() >= deadline || count > MAX_BYTES - output.size()) {
                        throw new IOException("Edition metadata limit reached");
                    }
                    output.write(chunk, 0, count);
                }
                Details found = parse(new String(output.toByteArray(), StandardCharsets.UTF_8));
                if (found != null) {
                    cached = found;
                    freshUntil = System.nanoTime() + TimeUnit.HOURS.toNanos(1);
                }
                return found;
            }
        } finally {
            connection.disconnect();
        }
    }

    Details parse(String page) {
        Matcher scripts = STRUCTURED.matcher(page);
        while (scripts.find()) {
            JSONObject source;
            try {
                source = new JSONObject(scripts.group(1).trim());
            } catch (JSONException invalid) {
                continue;
            }
            if (!"Book".equals(source.optString("@type")) || !url.equals(source.optString("url"))
                    || !isbn.equals(source.optString("isbn").replaceAll("[^0-9]", ""))) continue;
            JSONObject rating = source.optJSONObject("aggregateRating");
            double score = rating == null ? Double.NaN : rating.optDouble("ratingValue");
            long votes = rating == null ? 0 : rating.optLong("ratingCount", rating.optLong("reviewCount"));
            double scale = rating == null ? 5 : rating.optDouble("bestRating", 5);
            Double normalized = scale == 5 && score >= 1 && score <= 5 && votes > 0 ? score * 2 : null;
            return new Details(source.optString("description"), normalized, normalized == null ? 0 : votes);
        }
        return null;
    }

    static final class Details {
        final String description;
        final Double score;
        final long votes;

        Details(String description, Double score, long votes) {
            this.description = description;
            this.score = score;
            this.votes = votes;
        }
    }
}
