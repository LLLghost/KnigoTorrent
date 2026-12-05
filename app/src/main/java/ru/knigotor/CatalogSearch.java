package ru.knigotor;

import android.os.CancellationSignal;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Searches independent indexed torrent catalogs without opening or moving torrent payloads. */
public final class CatalogSearch {
    private static final int PREFETCH = 32;
    private static final int MAX_PAGE_SIZE = 200;

    private CatalogSearch() {
    }

    public static final class Source {
        public final String sourceId;
        public final String sourceKey;
        final CatalogDb database;

        public Source(String sourceKey, CatalogDb database) {
            this(sourceKey, sourceKey, database);
        }

        public Source(String sourceId, String sourceKey, CatalogDb database) {
            this.sourceId = Objects.requireNonNull(sourceId);
            this.sourceKey = Objects.requireNonNull(sourceKey);
            this.database = Objects.requireNonNull(database);
        }
    }

    public static final class Query {
        final String text;
        final String author;
        final String language;
        final String genre;
        final Set<String> excluded;
        final int order;
        final int media;

        public Query(String text, String author, String language, String genre,
                     Set<String> excluded, int order, int media) {
            this.text = text;
            this.author = author;
            this.language = language;
            this.genre = genre;
            this.excluded = excluded == null ? Collections.emptySet()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(excluded));
            this.order = order;
            this.media = media;
        }

        private Query withOrder(int newOrder) {
            return new Query(text, author, language, genre, excluded, newOrder, media);
        }
    }

    public static final class Hit {
        public final Source source;
        public final String sourceId;
        public final String sourceKey;
        public final Inpx.Book book;
        public final CatalogDb.Rating rating;
        public final String workKey;
        public final String workTitle;
        public final boolean workIsCollection;
        public final SeriesOrder.CollectionEdition collection;
        final String coverIsbn;

        private Hit(Source source, Inpx.Book book, WorkIdentity identity, CatalogDb.Rating rating) {
            this(source, book, identity, rating, null, "");
        }

        private Hit(Source source, Inpx.Book book, WorkIdentity identity, CatalogDb.Rating rating,
                    SeriesOrder.CollectionEdition collection, String coverIsbn) {
            this.source = source;
            this.sourceId = source.sourceId;
            this.sourceKey = source.sourceKey;
            this.book = book;
            this.coverIsbn = coverIsbn;
            this.collection = collection;
            workKey = editionKey(identity, collection, coverIsbn);
            workTitle = collection == null ? identity.title : collection.title;
            workIsCollection = collection != null || identity.collection;
            this.rating = workIsCollection && rating != null && rating.score != null
                    && !BookRatings.editionSpecific(rating) ? null : rating;
        }
    }

    private static String editionKey(WorkIdentity identity, SeriesOrder.CollectionEdition collection, String isbn) {
        if (collection != null) return "confirmed-collection\0" + collection.key;
        return identity.collection && !isbn.isEmpty() ? identity.key + "\0" + isbn : identity.key;
    }

    static Hit hit(Source source, Inpx.Book book, CatalogDb.Rating rating) {
        return new Hit(source, book, WorkIdentity.of(source.sourceKey, book), rating);
    }

    static Hit withRating(Hit hit, CatalogDb.Rating rating) {
        return new Hit(hit.source, hit.book, WorkIdentity.of(hit.sourceKey, hit.book), rating, hit.collection, hit.coverIsbn);
    }

    public static final class Pages {
        private final List<Source> sources;
        private final Query query;
        private final BiFunction<String, Inpx.Book, String> isbn;
        private final PriorityQueue<SourceRows> ready;
        private final Deque<Hit> covering = new ArrayDeque<>();
        private final Set<String> shown = new LinkedHashSet<>();
        private final CancellationSignal cancellation = new CancellationSignal();
        private boolean initialized;

        public Pages(List<Source> sources, Query query) {
            this(sources, query, (key, book) -> null);
        }

        Pages(List<Source> sources, Query query, BiFunction<String, Inpx.Book, String> isbn) {
            this.sources = distinct(sources);
            this.query = query.order == CatalogDb.ORDER_RANDOM ? query.withOrder(CatalogDb.ORDER_DEFAULT) : query;
            this.isbn = isbn;
            Comparator<CatalogDb.RankedRow> ranks = ranks(this.query);
            ready = new PriorityQueue<>((first, second) -> {
                int compared = ranks.compare(first.rows.peek(), second.rows.peek());
                return compared != 0 ? compared : first.source.sourceKey.compareTo(second.source.sourceKey);
            });
        }

        public synchronized List<Hit> next(int limit) {
            cancellation.throwIfCanceled();
            if (limit <= 0) return Collections.emptyList();
            int pageSize = Math.min(limit, MAX_PAGE_SIZE);
            if (!initialized) initialize();
            if (!covering.isEmpty()) {
                List<Hit> page = new ArrayList<>(Math.min(pageSize, covering.size()));
                while (page.size() < pageSize && !covering.isEmpty()) page.add(covering.removeFirst());
                return page;
            }
            List<RoutedBook> page = new ArrayList<>(pageSize);
            while (page.size() < pageSize && !ready.isEmpty()) {
                checkInterrupted();
                cancellation.throwIfCanceled();
                SourceRows current = ready.remove();
                Inpx.Book book = current.rows.remove().book;
                WorkIdentity identity = WorkIdentity.of(current.source.sourceKey, book);
                String saved = identity.collection || SeriesOrder.mayBeCollection(book)
                        ? BookCovers.isbn(isbn.apply(current.source.sourceKey, book)) : "";
                SeriesOrder.CollectionEdition edition = SeriesOrder.confirmedCollection(book, saved);
                RoutedBook match = new RoutedBook(current.source, book, identity, edition, saved);
                String key = editionKey(identity, edition, saved);
                if (shown.add(key)) page.add(match);
                if (current.ensureHead(query, cancellation)) ready.add(current);
            }
            return withRatings(page);
        }

        public synchronized boolean hasMore() {
            return initialized ? !ready.isEmpty() || !covering.isEmpty() : !sources.isEmpty();
        }

        public void cancel() {
            cancellation.cancel();
        }

        private void initialize() {
            List<SourceRows> heads = new ArrayList<>(sources.size());
            for (Source source : sources) {
                checkInterrupted();
                SourceRows candidates = new SourceRows(source);
                if (candidates.ensureHead(query, cancellation)) heads.add(candidates);
            }
            ready.addAll(heads);
            if (ready.isEmpty()) {
                int part = SeriesOrder.knownBookNumber(query.text, query.author);
                if (part > 0) {
                    for (CollectedEdition edition : collectEditions(sources, part, isbn, query, cancellation)) {
                        covering.addLast(edition.hits.get(0));
                    }
                }
            }
            initialized = true;
        }
    }

    private static final class SourceRows {
        final Source source;
        final Deque<CatalogDb.RankedRow> rows = new ArrayDeque<>(PREFETCH);
        int offset;
        boolean exhausted;

        SourceRows(Source source) {
            this.source = source;
        }

        boolean ensureHead(Query query, CancellationSignal cancellation) {
            if (rows.isEmpty() && !exhausted) {
                List<CatalogDb.RankedRow> batch = source.database.rankedRows(
                        source.sourceKey, query, PREFETCH, offset, cancellation);
                offset += batch.size();
                exhausted = batch.size() < PREFETCH;
                rows.addAll(batch);
            }
            return !rows.isEmpty();
        }
    }

    private static final class RoutedBook {
        final Source source;
        final Inpx.Book book;
        final WorkIdentity identity;
        final SeriesOrder.CollectionEdition collection;
        final String coverIsbn;

        RoutedBook(Source source, Inpx.Book book) {
            this(source, book, null);
        }

        RoutedBook(Source source, Inpx.Book book, SeriesOrder.CollectionEdition collection) {
            this(source, book, WorkIdentity.of(source.sourceKey, book), collection, "");
        }

        RoutedBook(Source source, Inpx.Book book, WorkIdentity identity,
                   SeriesOrder.CollectionEdition collection, String coverIsbn) {
            this.source = source;
            this.book = book;
            this.identity = identity;
            this.collection = collection;
            this.coverIsbn = coverIsbn;
        }
    }

    public static Hit random(List<Source> sources, Query query) {
        long total = 0;
        Source selected = null;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (Source source : distinct(sources)) {
            checkInterrupted();
            long count = source.database.matchingCount(source.sourceKey, query);
            if (count == 0) continue;
            total += count;
            if (random.nextLong(total) < count) selected = source;
        }
        if (selected == null) return null;

        List<CatalogDb.RankedRow> row = selected.database.rankedRows(selected.sourceKey,
                query.withOrder(CatalogDb.ORDER_RANDOM), 1, 0);
        if (row.isEmpty()) return null;
        Inpx.Book book = row.get(0).book;
        return new Hit(selected, book, WorkIdentity.of(selected.sourceKey, book),
                selected.database.rating(selected.sourceKey, book));
    }

    /** Resolves alternatives independently of the discovery page and its media filters. */
    public static List<Hit> variants(List<Source> sources, Hit anchor) {
        return variants(sources, anchor, (key, book) -> null);
    }

    static List<Hit> variants(List<Source> sources, Hit anchor, BiFunction<String, Inpx.Book, String> isbn) {
        List<Source> searchable = new ArrayList<>(sources);
        searchable.add(0, anchor.source);
        SeriesOrder.CollectionEdition edition = anchor.collection == null
                ? confirmCollection(anchor.sourceKey, anchor.book, isbn) : anchor.collection;
        if (edition != null) {
            List<RoutedBook> sameEdition = collectionRows(searchable, edition.first, isbn, null, null).get(edition.key);
            List<RoutedBook> candidates = new ArrayList<>();
            candidates.add(new RoutedBook(anchor.source, anchor.book, edition));
            String originalLocation = location(anchor.source, anchor.book);
            if (sameEdition != null) {
                for (RoutedBook row : sameEdition) {
                    if (!originalLocation.equals(location(row.source, row.book))) candidates.add(row);
                }
            }
            return withRatings(candidates);
        }
        WorkIdentity identity = WorkIdentity.of(anchor.sourceKey, anchor.book);
        VariantMatch match = new VariantMatch(anchor, identity, isbn);
        List<String> prefixes = identity.titlePrefixes(match.translationAliases);
        if (prefixes.isEmpty()) return Collections.singletonList(anchor);

        List<RoutedBook> matching = new ArrayList<>();
        Set<String> locations = new LinkedHashSet<>();
        matching.add(new RoutedBook(anchor.source, anchor.book));
        locations.add(location(anchor.source, anchor.book));
        for (Source source : distinct(searchable)) {
            for (String prefix : prefixes) {
                addVariants(matching, locations, match, source, prefix);
            }
        }
        return withRatings(matching);
    }

    public static List<Hit> variants(List<Source> sources, Source anchorSource, Inpx.Book anchor) {
        return variants(sources, anchorSource, anchor, (key, book) -> null);
    }

    static List<Hit> variants(List<Source> sources, Source anchorSource, Inpx.Book anchor,
                              BiFunction<String, Inpx.Book, String> isbn) {
        return variants(sources, new Hit(anchorSource, anchor,
                WorkIdentity.of(anchorSource.sourceKey, anchor),
                anchorSource.database.rating(anchorSource.sourceKey, anchor)), isbn);
    }

    static final class CollectedEdition {
        final String title;
        final List<String> contents;
        final List<Hit> hits;

        private CollectedEdition(SeriesOrder.CollectionEdition edition, List<Hit> hits) {
            title = edition.title;
            contents = edition.contents;
            this.hits = Collections.unmodifiableList(hits);
        }
    }

    static List<CollectedEdition> collections(List<Source> sources, Inpx.Book book, String anchorSourceKey,
                                               BiFunction<String, Inpx.Book, String> isbn) {
        String cachedIsbn = SeriesOrder.mayBeCollection(book) ? isbn.apply(anchorSourceKey, book) : null;
        int part = SeriesOrder.knownBookNumber(book, cachedIsbn);
        // A file may be ambiguous while the work this title refers to still has
        // separately confirmed editions containing it. Never offer the unverified file as a collection.
        if (part <= 0 && SeriesOrder.confirmedCollection(book, cachedIsbn) == null) {
            part = SeriesOrder.workPositionHint(book);
        }
        return collectEditions(sources, part, isbn, null, null);
    }

    private static List<CollectedEdition> collectEditions(List<Source> sources, int part,
                                                           BiFunction<String, Inpx.Book, String> isbn,
                                                           Query filters, CancellationSignal cancellation) {
        List<CollectedEdition> editions = new ArrayList<>();
        for (List<RoutedBook> rows : collectionRows(sources, part, isbn, filters, cancellation).values()) {
            editions.add(new CollectedEdition(rows.get(0).collection, withRatings(rows)));
        }
        editions.sort(Comparator.comparingInt((CollectedEdition edition) -> edition.contents.size())
                .thenComparing(edition -> edition.title, CatalogSearch::compareText));
        return editions;
    }

    private static Map<String, List<RoutedBook>> collectionRows(List<Source> sources, int part,
                                                                 BiFunction<String, Inpx.Book, String> isbn,
                                                                 Query filters, CancellationSignal cancellation) {
        if (part <= 0) return Collections.emptyMap();
        Set<String> prefixes = new LinkedHashSet<>();
        for (String alias : SeriesOrder.collectionTitleAliases(part)) {
            String prefix = CatalogDb.normalize(alias);
            if (prefix.isEmpty()) continue;
            if (filters != null && filters.media == 1) prefixes.add(prefix);
            else WorkIdentity.addTitlePrefixes(prefixes, prefix);
        }
        Map<String, List<RoutedBook>> groups = new LinkedHashMap<>();
        Set<String> examined = new LinkedHashSet<>();
        for (Source source : distinct(sources)) {
            for (String prefix : prefixes) {
                forEachTitle(source, prefix, filters, cancellation, book -> {
                    if (!examined.add(location(source, book))) return;
                    SeriesOrder.CollectionEdition edition = confirmCollection(source.sourceKey, book, isbn);
                    if (edition != null && edition.contains(part)) {
                        groups.computeIfAbsent(edition.key, unused -> new ArrayList<>())
                                .add(new RoutedBook(source, book, edition));
                    }
                });
            }
        }
        return groups;
    }

    private static SeriesOrder.CollectionEdition confirmCollection(
            String key, Inpx.Book book, BiFunction<String, Inpx.Book, String> isbn) {
        return SeriesOrder.mayBeCollection(book) ? SeriesOrder.confirmedCollection(book, isbn.apply(key, book)) : null;
    }

    private static final class VariantMatch {
        final Hit anchor;
        final WorkIdentity identity;
        final BiFunction<String, Inpx.Book, String> isbn;
        final boolean anchorNeedsEvidence;
        final String anchorIsbn;
        final List<String> translationAliases;

        VariantMatch(Hit anchor, WorkIdentity identity, BiFunction<String, Inpx.Book, String> isbn) {
            this.anchor = anchor;
            this.identity = identity;
            this.isbn = isbn;
            anchorNeedsEvidence = needsEditionEvidence(anchor.book, identity);
            anchorIsbn = anchorNeedsEvidence ? isbn.apply(anchor.sourceKey, anchor.book) : null;
            translationAliases = translationAliases(anchor.book, identity, anchorIsbn);
        }

        boolean matches(RoutedBook candidate) {
            boolean sameKey = identity.key.equals(candidate.identity.key);
            if (identity.collection) {
                String own = BookCovers.isbn(isbn.apply(anchor.sourceKey, anchor.book));
                String other = sameKey ? BookCovers.isbn(isbn.apply(candidate.source.sourceKey, candidate.book)) : "";
                return !own.isEmpty() && own.equals(other);
            }
            if (!sameKey && (translationAliases.isEmpty() || candidate.identity.collection)) return false;
            boolean candidateNeedsEvidence = needsEditionEvidence(candidate.book, candidate.identity);
            boolean mayBeCollection = SeriesOrder.mayBeCollection(candidate.book);
            String candidateIsbn = candidateNeedsEvidence || mayBeCollection
                    ? isbn.apply(candidate.source.sourceKey, candidate.book) : null;
            if (mayBeCollection && SeriesOrder.confirmedCollection(candidate.book, candidateIsbn) != null) return false;
            if (sameKey && !anchorNeedsEvidence && !candidateNeedsEvidence) return true;
            if (!translationAliases.isEmpty()) {
                List<String> aliases = translationAliases(candidate.book, candidate.identity, candidateIsbn);
                if (!aliases.isEmpty() && aliases.get(0).equals(translationAliases.get(0))) return true;
            }
            return sameKey && (SeriesOrder.needsEditionEvidence(anchor.book)
                    || SeriesOrder.needsEditionEvidence(candidate.book))
                    && SeriesOrder.canShareDownloadVariants(anchor.book, anchorIsbn, candidate.book, candidateIsbn);
        }

        private static boolean needsEditionEvidence(Inpx.Book book, WorkIdentity identity) {
            return SeriesOrder.needsEditionEvidence(book)
                    || SeriesOrder.needsEditionEvidence(identity.title, book.authors);
        }

        private static List<String> translationAliases(Inpx.Book book, WorkIdentity identity, String isbn) {
            return identity.collection ? Collections.emptyList()
                    : SeriesOrder.downloadTitleAliases(identity.title, book.authors, isbn);
        }
    }

    private static void addVariants(List<RoutedBook> matching, Set<String> locations,
                                    VariantMatch match, Source source, String titlePrefix) {
        forEachTitle(source, titlePrefix, null, null, book -> {
            String location = location(source, book);
            if (locations.contains(location)) return;
            RoutedBook candidate = new RoutedBook(source, book);
            if (match.matches(candidate)) {
                locations.add(location);
                matching.add(candidate);
            }
        });
    }

    private static void forEachTitle(Source source, String prefix, Query filters,
                                     CancellationSignal cancellation, Consumer<Inpx.Book> consume) {
        String previousTitle = null;
        long previousId = 0;
        while (true) {
            checkInterrupted();
            if (cancellation != null) cancellation.throwIfCanceled();
            List<CatalogDb.RankedRow> batch = source.database.titleRows(source.sourceKey, prefix, previousTitle,
                    previousId, PREFETCH, filters, cancellation);
            for (CatalogDb.RankedRow row : batch) consume.accept(row.book);
            if (batch.size() < PREFETCH) return;
            CatalogDb.RankedRow last = batch.get(batch.size() - 1);
            previousTitle = last.titleKey;
            previousId = last.rowId;
        }
    }

    private static String location(Source source, Inpx.Book book) {
        return source.sourceKey + '\0' + CatalogDb.ratingKey(book);
    }

    private static List<Source> distinct(List<Source> sources) {
        Map<String, Source> result = new LinkedHashMap<>();
        for (Source source : sources) result.putIfAbsent(source.sourceKey, source);
        return new ArrayList<>(result.values());
    }

    private static List<Hit> withRatings(List<RoutedBook> routed) {
        Map<Source, List<Inpx.Book>> bySource = new LinkedHashMap<>();
        for (RoutedBook item : routed) {
            bySource.computeIfAbsent(item.source, unused -> new ArrayList<>()).add(item.book);
        }
        Map<Source, Map<String, CatalogDb.Rating>> ratings = new LinkedHashMap<>();
        for (Map.Entry<Source, List<Inpx.Book>> group : bySource.entrySet()) {
            Source source = group.getKey();
            ratings.put(source, source.database.ratingsFor(source.sourceKey, group.getValue()));
        }
        List<Hit> result = new ArrayList<>(routed.size());
        for (RoutedBook item : routed) {
            CatalogDb.Rating rating = ratings.get(item.source).get(CatalogDb.ratingKey(item.book));
            result.add(new Hit(item.source, item.book, item.identity, rating, item.collection, item.coverIsbn));
        }
        return result;
    }

    private static Comparator<CatalogDb.RankedRow> ranks(Query query) {
        String normalized = CatalogDb.normalizedQuery(query.text);
        boolean exact = normalized.codePointCount(0, normalized.length()) >= 2;
        boolean bySeries = query.author != null && !CatalogDb.normalize(query.author).isEmpty();
        Comparator<CatalogDb.RankedRow> title = (left, right) -> compareText(left.titleKey, right.titleKey);
        Comparator<CatalogDb.RankedRow> exactTitle = Comparator.comparing(row -> !row.titleKey.equals(normalized));
        Comparator<CatalogDb.RankedRow> id = Comparator.comparingLong(row -> row.rowId);
        switch (query.order) {
            case CatalogDb.ORDER_TITLE: return title.thenComparing(id);
            case CatalogDb.ORDER_AUTHOR:
                return Comparator.comparing((CatalogDb.RankedRow row) -> row.authorKey, CatalogSearch::compareText)
                        .thenComparing(title).thenComparing(id);
            case CatalogDb.ORDER_RATING:
                Comparator<CatalogDb.RankedRow> ratings = Comparator.comparing(
                        (CatalogDb.RankedRow row) -> row.ratingScore, CatalogSearch::compareScore)
                        .thenComparing(Comparator.comparingLong(
                                (CatalogDb.RankedRow row) -> row.ratingVotes).reversed());
                if (exact) ratings = ratings.thenComparing(exactTitle);
                return ratings.thenComparing(title).thenComparing(id);
            default:
                if (bySeries) {
                    return Comparator.comparing((CatalogDb.RankedRow row) -> row.seriesKey.isEmpty())
                            .thenComparing(row -> row.seriesKey, CatalogSearch::compareText)
                            .thenComparing(row -> row.seriesPosition, CatalogSearch::comparePosition)
                            .thenComparing(title).thenComparing(id);
                }
                return exact ? exactTitle.thenComparing(id) : id;
        }
    }

    // SQLite BINARY sorts the UTF-8 encoding, which orders scalar values, rather than UTF-16 units.
    private static int compareText(String left, String right) {
        int li = 0;
        int ri = 0;
        while (li < left.length() && ri < right.length()) {
            int l = left.codePointAt(li);
            int r = right.codePointAt(ri);
            if (l != r) return Integer.compare(l, r);
            li += Character.charCount(l);
            ri += Character.charCount(r);
        }
        return Integer.compare(left.length() - li, right.length() - ri);
    }

    private static int comparePosition(Double left, Double right) {
        if (left == null) return right == null ? 0 : 1;
        if (right == null) return -1;
        return left.doubleValue() == right.doubleValue() ? 0 : Double.compare(left, right);
    }

    private static int compareScore(Double left, Double right) {
        if (left == null) return right == null ? 0 : 1;
        if (right == null) return -1;
        return left.doubleValue() == right.doubleValue() ? 0 : Double.compare(right, left);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
    }
}
