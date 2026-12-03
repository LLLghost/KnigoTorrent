package ru.knigotor;

import android.content.Context;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ru.knigotor.core.Inpx;

/** Turns public reading lists and local themes into books that can be opened in this catalog. */
final class DiscoveryShelves {
    private static final int MAX_TILES = 20;
    private static final int MAX_LOCAL_GROUPS = 8;

    private static final class Theme {
        final int title;
        final List<String> genres;

        Theme(int title, String... genres) {
            this.title = title;
            this.genres = Arrays.asList(genres);
        }
    }

    private static final List<Theme> THEMES = Arrays.asList(
            new Theme(R.string.disc_space, "sf_space_opera", "sf_space"),
            new Theme(R.string.disc_fantasy, "sf_fantasy", "fantasy", "foreign_fantasy", "russian_fantasy"),
            new Theme(R.string.disc_humorous, "humor_fantasy", "sf_humor", "sf_fantasy_irony"),
            new Theme(R.string.disc_cyberpunk, "sf_cyberpunk", "cyberpunk"),
            new Theme(R.string.disc_steampunk, "sf_stimpank", "sf_steampunk"),
            new Theme(R.string.disc_after, "sf_postapocalyptic"),
            new Theme(R.string.disc_time, "hronoopera", "sf_history", "alternative_history"),
            new Theme(R.string.disc_sf, "sf", "sf_science_fiction", "foreign_sf"),
            new Theme(R.string.disc_urban, "sf_fantasy_city", "city_fantasy"),
            new Theme(R.string.disc_magic, "magician_book", "dragon_fantasy", "fairy_fantasy"),
            new Theme(R.string.disc_game, "sf_litrpg", "litrpg"),
            new Theme(R.string.disc_horror, "sf_horror", "sf_mystic", "gothic_novel"),
            new Theme(R.string.disc_mystery, "det_classic", "detective", "det_history", "det_cozy"),
            new Theme(R.string.disc_spies, "det_espionage", "det_political"),
            new Theme(R.string.disc_thriller, "thriller_psychological", "thriller", "det_hard"),
            new Theme(R.string.disc_voyages, "adv_maritime", "adv_geo", "adventure"),
            new Theme(R.string.disc_past, "prose_history", "adv_history", "historical_fantasy"),
            new Theme(R.string.disc_classics, "prose_rus_classic", "prose_classic", "prose_su_classics"),
            new Theme(R.string.disc_modern, "prose_contemporary", "russian_contemporary", "foreign_contemporary"),
            new Theme(R.string.disc_short, "short_story", "prose_short", "narrative"),
            new Theme(R.string.disc_myth, "antique_myths", "folklore", "modern_tale"),
            new Theme(R.string.disc_romance, "love_history", "love_contemporary", "love"),
            new Theme(R.string.disc_war, "prose_military"),
            new Theme(R.string.disc_words, "poetry", "drama", "essay"));

    private DiscoveryShelves() {}

    static final class Shelf {
        final int title;
        final String source;
        final int preference;
        final List<CatalogSearch.Hit> books;

        Shelf(int title, String source, int preference, List<CatalogSearch.Hit> books) {
            this.title = title;
            this.source = source;
            this.preference = preference;
            this.books = Collections.unmodifiableList(books);
        }
    }

    static List<Shelf> local(Context context, List<CatalogSearch.Source> sources, int media, Set<String> excluded) {
        Map<String, Integer> weights = ReadingTaste.weights(context);
        if (weights.isEmpty()) {
            seedFromShelf(context, sources);
            weights = ReadingTaste.weights(context);
        }
        Map<String, Integer> ranking = weights;
        Map<CatalogSearch.Source, Set<String>> genresBySource = new LinkedHashMap<>();
        for (CatalogSearch.Source source : sources) {
            genresBySource.put(source, new LinkedHashSet<>(source.database.genres(source.sourceKey)));
        }
        List<Theme> eligible = new ArrayList<>(THEMES);
        eligible.sort(Comparator.comparingInt((Theme theme) -> preference(ranking, theme.genres)).reversed());
        List<Shelf> shelves = new ArrayList<>();
        for (Theme theme : eligible) {
            if (Thread.currentThread().isInterrupted() || shelves.size() >= MAX_LOCAL_GROUPS) break;
            Map<String, CatalogSearch.Hit> books = new LinkedHashMap<>();
            for (Map.Entry<CatalogSearch.Source, Set<String>> catalog : genresBySource.entrySet()) {
                CatalogSearch.Source source = catalog.getKey();
                for (String code : theme.genres) {
                    if (!catalog.getValue().contains(code) || excluded.contains(code)) continue;
                    CatalogSearch.Query query = new CatalogSearch.Query("", "", "", code, excluded,
                            CatalogDb.ORDER_RATING, media);
                    List<CatalogDb.RankedRow> rows = source.database.rankedRows(source.sourceKey, query, MAX_TILES, 0);
                    addRows(source, rows, books);
                    if (books.size() >= MAX_TILES) break;
                }
                if (books.size() >= MAX_TILES) break;
            }
            if (!books.isEmpty()) {
                shelves.add(new Shelf(theme.title, "", preference(ranking, theme.genres),
                        new ArrayList<>(books.values())));
            }
        }
        return shelves;
    }

    private static void seedFromShelf(Context context, List<CatalogSearch.Source> sources) {
        // Older builds stored title and author for catalog downloads, but not genre.
        // Seed only unambiguous work identities and avoid guessing from filenames or sending queries.
        Map<String, ShelfFiles.Item> history = new LinkedHashMap<>();
        for (ShelfFiles.Item item : ShelfFiles.items(context)) {
            if (item.coverTitle.isEmpty() || item.author.isEmpty()) continue;
            String key = CatalogDb.normalize(item.coverTitle) + '\u0000' + CatalogDb.normalize(item.author);
            history.putIfAbsent(key, item);
            if (history.size() >= 80) break;
        }
        if (history.isEmpty()) return;
        LinkedHashSet<String> titles = new LinkedHashSet<>();
        for (ShelfFiles.Item item : history.values()) titles.add(CatalogDb.normalize(item.coverTitle));
        Map<String, List<Row>> matches = new HashMap<>();
        for (CatalogSearch.Source source : sources) {
            if (Thread.currentThread().isInterrupted()) return;
            for (CatalogDb.RankedRow row : source.database.collectionTitleRows(source.sourceKey,
                    new ArrayList<>(titles), 0, Collections.emptySet())) {
                matches.computeIfAbsent(row.titleKey, key -> new ArrayList<>()).add(new Row(source, row));
            }
        }
        List<ShelfFiles.Item> items = new ArrayList<>(history.values());
        Collections.reverse(items);
        for (ShelfFiles.Item item : items) {
            String key = null, genres = "";
            boolean ambiguous = false;
            for (Row hit : matches.getOrDefault(CatalogDb.normalize(item.coverTitle), Collections.emptyList())) {
                if (!MetadataNames.sameAuthors(hit.data.book.authors, Inpx.authorsFromLabel(item.author))) continue;
                String candidate = WorkIdentity.of(hit.source.sourceKey, hit.data.book).key;
                if (key != null && !key.equals(candidate)) {
                    ambiguous = true;
                    break;
                }
                key = candidate;
                genres = hit.data.book.genre;
            }
            if (!ambiguous && key != null) ReadingTaste.record(context, key, genres);
        }
    }

    static List<Shelf> online(Context context, List<CatalogSearch.Source> sources, int media, Set<String> excluded,
                              List<OpenDiscoveryCollections.Group> groups) {
        Map<String, Integer> weights = ReadingTaste.weights(context);
        List<Shelf> shelves = new ArrayList<>();
        for (OpenDiscoveryCollections.Group group : groups) {
            if (Thread.currentThread().isInterrupted()) break;
            if (!group.genre.isEmpty() && excluded.contains(group.genre)) continue;
            LinkedHashSet<String> titleKeys = new LinkedHashSet<>();
            for (OpenDiscoveryCollections.Entry entry : group.entries) {
                String key = CatalogDb.normalize(entry.title);
                if (!key.isEmpty()) titleKeys.add(key);
                if (titleKeys.size() >= 100) break;
            }
            Map<String, List<Row>> byTitle = new HashMap<>();
            for (CatalogSearch.Source source : sources) {
                List<CatalogDb.RankedRow> rows = source.database.collectionTitleRows(source.sourceKey,
                        new ArrayList<>(titleKeys), media, excluded);
                for (CatalogDb.RankedRow row : rows) {
                    byTitle.computeIfAbsent(row.titleKey, key -> new ArrayList<>()).add(new Row(source, row));
                }
            }
            Map<String, CatalogSearch.Hit> books = new LinkedHashMap<>();
            for (OpenDiscoveryCollections.Entry entry : group.entries) {
                if (books.size() >= MAX_TILES) break;
                for (Row candidate : byTitle.getOrDefault(CatalogDb.normalize(entry.title), Collections.emptyList())) {
                    Inpx.Book book = candidate.data.book;
                    if (entry.authors.isEmpty() || !MetadataNames.sameAuthors(book.authors, entry.authors)) continue;
                    addRows(candidate.source, Collections.singletonList(candidate.data), books);
                    break;
                }
            }
            if (books.size() >= 2) shelves.add(new Shelf(group.titleRes, group.source,
                    weights.getOrDefault(group.genre, 0), new ArrayList<>(books.values())));
        }
        shelves.sort(Comparator.comparingInt((Shelf shelf) -> shelf.preference).reversed());
        return shelves;
    }

    private static final class Row {
        final CatalogSearch.Source source;
        final CatalogDb.RankedRow data;
        Row(CatalogSearch.Source source, CatalogDb.RankedRow data) {
            this.source = source;
            this.data = data;
        }
    }

    private static int preference(Map<String, Integer> weights, List<String> genres) {
        int score = 0;
        for (String genre : genres) score += weights.getOrDefault(genre, 0);
        return score;
    }

    private static void addRows(CatalogSearch.Source source, List<CatalogDb.RankedRow> rows,
                                Map<String, CatalogSearch.Hit> books) {
        List<Inpx.Book> candidates = new ArrayList<>();
        for (CatalogDb.RankedRow row : rows) candidates.add(row.book);
        Map<String, CatalogDb.Rating> ratings = source.database.ratingsFor(source.sourceKey, candidates);
        for (Inpx.Book book : candidates) {
            if (books.size() >= MAX_TILES) break;
            String work = WorkIdentity.of(source.sourceKey, book).key;
            books.putIfAbsent(work, CatalogSearch.hit(source, book, ratings.get(CatalogDb.ratingKey(book))));
        }
    }
}
