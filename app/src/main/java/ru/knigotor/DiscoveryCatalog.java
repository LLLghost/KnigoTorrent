package ru.knigotor;

import ru.knigotor.core.Inpx;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Offline discovery from already-indexed sources and their locally saved ratings. */
public final class DiscoveryCatalog {
    private static final double HIGH_SCORE = 7.5;
    private static final int MAX_SHELF = 16;
    private static final int GENRE_CHIPS = 8;
    private static final int WINDOW_SIZE = 32;

    private DiscoveryCatalog() {
    }

    public static final class Snapshot {
        public final CatalogSearch.Hit featured;
        public final List<CatalogSearch.Hit> highlyRated;
        public final List<CatalogSearch.Hit> audio;
        public final List<CatalogSearch.Hit> more;
        public final List<String> genres;
        public final boolean hasHighRatings;

        private Snapshot(CatalogSearch.Hit featured, List<CatalogSearch.Hit> highlyRated,
                         List<CatalogSearch.Hit> audio, List<CatalogSearch.Hit> more, List<String> genres) {
            this.featured = featured;
            this.highlyRated = Collections.unmodifiableList(highlyRated);
            this.audio = Collections.unmodifiableList(audio);
            this.more = Collections.unmodifiableList(more);
            this.genres = Collections.unmodifiableList(genres);
            hasHighRatings = isRated(featured) || !highlyRated.isEmpty();
        }
    }

    public static Snapshot load(List<CatalogSearch.Source> sources, int media, int limit) {
        return load(sources, media, limit, Collections.emptySet());
    }

    public static Snapshot load(List<CatalogSearch.Source> sources, int media, int limit,
                                Set<String> excludedGenres) {
        if (limit <= 0) return new Snapshot(null, Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());

        int shelfSize = Math.min(limit, MAX_SHELF);
        Set<String> excluded = normalizedGenres(excludedGenres);
        Map<String, CatalogSearch.Source> unique = new LinkedHashMap<>();
        for (CatalogSearch.Source source : sources) unique.putIfAbsent(source.sourceKey, source);
        List<Candidate> rated = new ArrayList<>();
        List<List<Candidate>> sampledBySource = new ArrayList<>();
        long day = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis());
        for (CatalogSearch.Source source : unique.values()) {
            checkInterrupted();
            long count = source.database.count(source.sourceKey);
            if (count == 0) continue;
            int poolSize = Math.max(WINDOW_SIZE, shelfSize * 3);
            for (CatalogDb.RankedRow row : source.database.discoveryRatedRows(source.sourceKey,
                    media, excluded, HIGH_SCORE, poolSize)) {
                rated.add(new Candidate(source, row));
            }
            sampledBySource.add(sample(source, count, day, media, excluded));
        }

        rated.sort(Comparator
                .comparing((Candidate candidate) -> candidate.row.ratingScore, Comparator.reverseOrder())
                .thenComparing(Comparator.comparingLong((Candidate candidate) -> candidate.row.ratingVotes).reversed())
                .thenComparing(candidate -> candidate.row.titleKey)
                .thenComparing(candidate -> candidate.source.sourceKey)
                .thenComparingLong(candidate -> candidate.row.rowId));
        List<Candidate> sampled = interleave(sampledBySource);
        Candidate featured = !rated.isEmpty() ? rated.get(0) : sampled.isEmpty() ? null : sampled.get(0);

        Set<String> shown = new LinkedHashSet<>();
        if (featured != null) shown.add(featured.workKey);
        List<Candidate> highlyRated = pick(rated, shown, shelfSize, false);
        List<Candidate> audio = media == 1 ? Collections.emptyList() : pick(sampled, shown, shelfSize, true);
        List<Candidate> more = pick(sampled, shown, shelfSize, false);

        List<Candidate> selected = new ArrayList<>(1 + highlyRated.size() + audio.size() + more.size());
        if (featured != null) selected.add(featured);
        selected.addAll(highlyRated);
        selected.addAll(audio);
        selected.addAll(more);
        Map<Candidate, CatalogSearch.Hit> books = annotate(selected);

        List<CatalogSearch.Hit> confirmedRatings = hits(highlyRated, books);
        confirmedRatings.removeIf(hit -> !isRated(hit));
        return new Snapshot(books.get(featured), confirmedRatings, hits(audio, books), hits(more, books),
                genres(sampled, rated));
    }

    private static final class Candidate {
        final CatalogSearch.Source source;
        final CatalogDb.RankedRow row;
        final String workKey;

        Candidate(CatalogSearch.Source source, CatalogDb.RankedRow row) {
            this.source = source;
            this.row = row;
            workKey = WorkIdentity.of(source.sourceKey, row.book).key;
        }
    }

    private static List<Candidate> sample(CatalogSearch.Source source, long count, long day,
                                          int media, Set<String> excluded) {
        Random dayOrder = new Random(day ^ ((long) source.sourceKey.hashCode() << 32));
        Set<Long> starts = new LinkedHashSet<>();
        starts.add(1 + (long) (dayOrder.nextDouble() * count));
        starts.add(1 + (long) (dayOrder.nextDouble() * count));
        // Direct audio files can be appended after a large text INPX index.
        starts.add(Math.max(1, count - WINDOW_SIZE + 1));
        starts.add(1L);

        Map<Long, Candidate> distinct = new LinkedHashMap<>();
        for (long start : starts) {
            checkInterrupted();
            for (CatalogDb.RankedRow row : source.database.discoveryWindow(source.sourceKey, start, WINDOW_SIZE)) {
                if (distinct.containsKey(row.rowId)
                        || !matchesMedia(row.book, media) || excluded(row.book, excluded)) continue;
                distinct.put(row.rowId, new Candidate(source, row));
            }
        }
        return new ArrayList<>(distinct.values());
    }

    private static boolean matchesMedia(Inpx.Book book, int media) {
        if (media == 0) return true;
        return media == (BookMedia.audio(book) ? 2 : 1);
    }

    private static boolean excluded(Inpx.Book book, Set<String> excluded) {
        if (excluded.isEmpty()) return false;
        for (String code : book.genre.split(":")) {
            if (excluded.contains(CatalogDb.filterCode(code))) return true;
        }
        return false;
    }

    private static Set<String> normalizedGenres(Set<String> excludedGenres) {
        if (excludedGenres == null || excludedGenres.isEmpty()) return Collections.emptySet();
        Set<String> normalized = new LinkedHashSet<>();
        for (String genre : excludedGenres) {
            String code = CatalogDb.filterCode(genre);
            if (!code.isEmpty() && code.indexOf(':') < 0) normalized.add(code);
        }
        return normalized;
    }

    private static List<Candidate> interleave(List<List<Candidate>> groups) {
        int count = 0;
        int longest = 0;
        for (List<Candidate> group : groups) {
            count += group.size();
            longest = Math.max(longest, group.size());
        }

        List<Candidate> result = new ArrayList<>(count);
        for (int index = 0; index < longest; index++) {
            for (List<Candidate> group : groups) {
                if (index < group.size()) result.add(group.get(index));
            }
        }
        return result;
    }

    private static List<Candidate> pick(List<Candidate> candidates, Set<String> shown, int limit,
                                        boolean audioOnly) {
        List<Candidate> result = new ArrayList<>(limit);
        for (Candidate candidate : candidates) {
            if (audioOnly && !BookMedia.audio(candidate.row.book)) continue;
            if (!shown.add(candidate.workKey)) continue;
            result.add(candidate);
            if (result.size() >= limit) break;
        }
        return result;
    }

    private static Map<Candidate, CatalogSearch.Hit> annotate(List<Candidate> candidates) {
        Map<CatalogSearch.Source, List<Inpx.Book>> grouped = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            grouped.computeIfAbsent(candidate.source, ignored -> new ArrayList<>()).add(candidate.row.book);
        }

        Map<CatalogSearch.Source, Map<String, CatalogDb.Rating>> ratings = new LinkedHashMap<>();
        for (Map.Entry<CatalogSearch.Source, List<Inpx.Book>> group : grouped.entrySet()) {
            checkInterrupted();
            CatalogSearch.Source source = group.getKey();
            ratings.put(source, source.database.ratingsFor(source.sourceKey, group.getValue()));
        }

        Map<Candidate, CatalogSearch.Hit> result = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            Inpx.Book book = candidate.row.book;
            CatalogDb.Rating rating = ratings.get(candidate.source).get(CatalogDb.ratingKey(book));
            result.put(candidate, CatalogSearch.hit(candidate.source, book, rating));
        }
        return result;
    }

    private static List<CatalogSearch.Hit> hits(List<Candidate> selected, Map<Candidate, CatalogSearch.Hit> all) {
        List<CatalogSearch.Hit> result = new ArrayList<>(selected.size());
        for (Candidate candidate : selected) result.add(all.get(candidate));
        return result;
    }

    private static List<String> genres(List<Candidate> sampled, List<Candidate> rated) {
        Map<String, Integer> frequency = new LinkedHashMap<>();
        Set<String> works = new LinkedHashSet<>();
        countGenres(sampled, works, frequency);
        countGenres(rated, works, frequency);
        List<String> codes = new ArrayList<>(frequency.keySet());
        codes.sort(Comparator.comparingInt((String code) -> frequency.get(code)).reversed()
                .thenComparing(Comparator.naturalOrder()));
        return new ArrayList<>(codes.subList(0, Math.min(GENRE_CHIPS, codes.size())));
    }

    private static void countGenres(List<Candidate> candidates, Set<String> works,
                                    Map<String, Integer> frequency) {
        for (Candidate candidate : candidates) {
            if (!works.add(candidate.workKey)) continue;
            Set<String> present = new LinkedHashSet<>();
            for (String part : candidate.row.book.genre.split(":")) {
                String code = CatalogDb.filterCode(part);
                if (!code.isEmpty()) present.add(code);
            }
            for (String code : present) frequency.merge(code, 1, Integer::sum);
        }
    }

    private static boolean isRated(CatalogSearch.Hit hit) {
        return hit != null && hit.rating != null && hit.rating.score != null
                && hit.rating.score >= HIGH_SCORE && hit.rating.votes > 0;
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
    }
}
