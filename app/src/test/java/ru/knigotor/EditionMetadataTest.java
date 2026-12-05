package ru.knigotor;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import ru.knigotor.core.Inpx;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class EditionMetadataTest {
    private static final String ISBN = "9785041000141";
    private static final String OTHER = "9785699182152";
    private static final String TITLE = "Я, робот";

    @Test public void exactSearchKeepsOrdinaryBooksAndDifferentCollectionEditionsSeparate() throws Exception {
        Inpx.Book separate = book(TITLE, "single.fb2");
        Inpx.Book first = book(TITLE + " [сборник]", "first.fb2");
        Inpx.Book second = book(TITLE + " [сборник]", "second.fb2");
        try (CatalogDb database = new CatalogDb(RuntimeEnvironment.getApplication(), "generic-editions-fixture")) {
            database.replaceDirect("fixture", Arrays.asList(separate, first, second));
            database.saveRating("fixture", new CatalogDb.Rating(first.archive, first.file, 9.0, 7,
                    OpenLibraryRatings.PROVIDER, "https://openlibrary.org/works/OL100W", 1));
            CatalogSearch.Source source = new CatalogSearch.Source("fixture", database);
            List<CatalogSearch.Source> sources = Collections.singletonList(source);
            java.util.function.BiFunction<String, Inpx.Book, String> isbn = (key, b) ->
                    b.file.equals("first.fb2") ? ISBN : b.file.equals("second.fb2") ? OTHER : "";
            CatalogSearch.Pages pages = new CatalogSearch.Pages(sources,
                    new CatalogSearch.Query("я робот", "", "ru", "", Collections.emptySet(), CatalogDb.ORDER_RATING, 0), isbn);
            List<CatalogSearch.Hit> results = pages.next(10);
            assertEquals(3, results.size());
            CatalogSearch.Hit collection = results.stream().filter(h -> h.book.sameBook(first)).findFirst().get();
            CatalogSearch.Hit alternative = results.stream().filter(h -> h.book.sameBook(second)).findFirst().get();
            assertTrue(collection.workIsCollection);
            assertNull(collection.rating);
            assertEquals(ISBN, collection.coverIsbn);
            assertNotEquals(collection.workKey, alternative.workKey);
            assertNotEquals(BookMetadataHints.cover(first, ISBN, null).key, BookMetadataHints.cover(second, OTHER, null).key);
            assertFalse(BookMetadataHints.cover(separate, "", null).collection);
            assertEquals(1, CatalogSearch.variants(sources, collection, isbn).size());
        }
    }

    @Test public void usesIsbnAndAcceptsOnlyAnExplicitlyLinkedCollectionRating() throws Exception {
        Inpx.Book anthology = book(TITLE + " [сборник]", "collection.fb2");
        List<String> requests = new ArrayList<>();
        EditionMetadata.Edition edition = EditionMetadata.lookup(new EditionMetadata.Query(anthology, ISBN), path -> {
            requests.add(path);
            if (path.contains("/search-editions")) return search(643, TITLE, "Айзек Азимов");
            return edition(643, TITLE, "авторский сборник", "978-5-04-100014-1", 15);
        });
        assertTrue(requests.get(0).endsWith("q=" + ISBN));
        assertEquals("/images/editions/643", edition.cover);
        assertEquals("Fixture edition description", edition.description);
        assertEquals("https://fantlab.ru/edition643", edition.url());
        CatalogDb.Rating scored = EditionMetadata.rating(anthology, edition, 10, path -> {
            assertEquals("https://api.fantlab.ru/work/15", path);
            return work(15, "сборник", 101, 102);
        });
        assertEquals(8.7, scored.score, 0.0001);
        assertEquals(19, scored.votes);
        assertEquals(EditionMetadata.PROVIDER, scored.provider);
        assertNull(EditionMetadata.rating(anthology, edition, 10, path -> work(15, "роман", 101, 102)).score);
    }

    @Test public void titleOnlyRequiresOneExactAuthorTitleLanguageAndCollectionType() throws Exception {
        Inpx.Book anthology = book(TITLE + " [сборник]", "collection.fb2");
        EditionMetadata.Query query = new EditionMetadata.Query(anthology, "");
        assertNotNull(EditionMetadata.lookup(query, path -> path.contains("search-editions")
                ? search(643, TITLE, "Айзек Азимов") : edition(643, TITLE, "сборник", "", 0)));
        assertNull(EditionMetadata.lookup(query, path -> path.contains("search-editions")
                ? search(643, TITLE, "Айзек Азимов") : edition(643, TITLE, "роман", "", 0)));
        JSONObject ambiguous = search(643, TITLE, "Айзек Азимов");
        ambiguous.getJSONArray("matches").put(candidate(777, TITLE, "Айзек Азимов"));
        ambiguous.put("total_found", 2);
        assertNull(EditionMetadata.lookup(query, path -> {
            assertTrue(path.contains("search-editions"));
            return ambiguous;
        }));
        EditionMetadata.Query exact = new EditionMetadata.Query(anthology, ISBN);
        assertNull(EditionMetadata.lookup(exact, path -> path.contains("search-editions")
                ? search(643, TITLE, "Айзек Азимов") : edition(643, TITLE, "сборник", OTHER, 0)));
        JSONObject wrongLanguage = edition(643, TITLE, "сборник", ISBN, 0).put("lang_code", "en");
        assertNull(EditionMetadata.lookup(exact, path -> path.contains("search-editions")
                ? search(643, TITLE, "Айзек Азимов") : wrongLanguage));
    }

    @Test public void retriesEquivalentIsbnTenWhenOnlyOlderIdentifierIsIndexed() throws Exception {
        Inpx.Book anthology = book(TITLE + " [сборник]", "older.fb2");
        List<String> paths = new ArrayList<>();
        JSONObject empty = new JSONObject().put("total_found", 0).put("matches", new JSONArray());
        EditionMetadata.Edition found = EditionMetadata.lookup(new EditionMetadata.Query(anthology, "9785864660034"), path -> {
            paths.add(path);
            if (path.endsWith("q=9785864660034")) return empty;
            if (path.endsWith("q=5864660035")) return search(643, TITLE, "Айзек Азимов");
            return edition(643, TITLE, "сборник", "5-86466-003-5", 0);
        });
        assertNotNull(found);
        assertEquals(3, paths.size());
    }

    @Test public void rejectsRatingsForAnAbridgementAndAcceptsIdenticalComposition() throws Exception {
        Inpx.Book anthology = book(TITLE + " [сборник]", "collection.fb2");
        EditionMetadata.Edition matched = EditionMetadata.lookup(new EditionMetadata.Query(anthology, ISBN),
                path -> path.contains("search-editions") ? search(643, TITLE, "Айзек Азимов")
                        : edition(643, TITLE, "сборник", ISBN, 0));
        assertEquals(Arrays.asList(101L, 102L), matched.works);
        BookAnnotationProvider.Request exact = path -> path.contains("search-works")
                ? new JSONArray().put(workSearch(71, "рассказ")).put(workSearch(15, "сборник"))
                : work(15, "сборник", 101, 102);
        BookAnnotationProvider.Request abridged = path -> path.contains("search-works")
                ? new JSONArray().put(workSearch(15, "сборник")) : work(15, "сборник", 101, 102, 103);
        assertEquals(8.7, EditionMetadata.rating(anthology, matched, 10, exact).score, 0.001);
        assertNull(EditionMetadata.rating(anthology, matched, 10, abridged).score);
    }

    private static Inpx.Book book(String title, String file) {
        return new Inpx.Book(title, "Азимов Айзек", "", "sf", "ru", "fixture.zip", file, 100);
    }

    private static JSONObject candidate(long id, String title, String author) {
        try {
            return new JSONObject().put("edition_id", id).put("name", title).put("autors", "[autor=6]" + author + "[/autor]");
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private static JSONObject search(long id, String title, String author) {
        try {
            return new JSONObject().put("total_found", 1).put("matches", new JSONArray().put(candidate(id, title, author)));
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private static JSONObject edition(long id, String title, String type, String isbn, long work) {
        try {
            return new JSONObject().put("edition_id", id).put("edition_name", title).put("edition_type", type)
                    .put("edition_work_id", work).put("isbns", new JSONArray().put(isbn)).put("lang_code", "ru")
                    .put("creators", new JSONObject().put("authors", new JSONArray().put(
                            new JSONObject().put("name", "Айзек Азимов").put("type", "autor"))))
                    .put("image", "/images/editions/" + id)
                    .put("content", new JSONArray().put("<a href=\"/work101\">First piece</a>")
                            .put("<a href=\"/work102\">Other piece</a>"))
                    .put("description", "Fixture edition description");
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private static JSONObject workSearch(long id, String type) {
        try {
            return new JSONObject().put("work_id", id).put("name_show_im", type).put("rusname", TITLE)
                    .put("all_autor_rusname", "Айзек Азимов");
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }

    private static JSONObject work(long id, String type, long... children) {
        try {
            JSONArray items = new JSONArray();
            for (long child : children) items.put(new JSONObject().put("work_id", child).put("deep", 1));
            return new JSONObject().put("work_id", id).put("work_type", type)
                    .put("rating", new JSONObject().put("voters", 19).put("rating", "8.7")).put("children", items);
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }
}
