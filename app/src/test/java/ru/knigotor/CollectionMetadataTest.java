package ru.knigotor;

import android.app.Activity;
import android.graphics.Bitmap;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class CollectionMetadataTest {
    private static final String FIRST_ISBN = "9785041052386";
    private static final String SECOND_ISBN = "9785041137878";

    @Test public void searchAndCardKeepSameTitleCollectionSeparateFromStandalone() throws Exception {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        Inpx.Book work = book("Отказ всех систем", "standalone.fb2");
        Inpx.Book bundle = book("Отказ всех систем", "bundle.fb2");
        try (CatalogDb database = new CatalogDb(RuntimeEnvironment.getApplication(), "collection-metadata-fixture")) {
            database.replaceDirect("fixture", Arrays.asList(work, bundle));
            CatalogSearch.Pages pages = new CatalogSearch.Pages(
                    Collections.singletonList(new CatalogSearch.Source("fixture", database)),
                    new CatalogSearch.Query("отказ всех", "", "ru", "", Collections.emptySet(), CatalogDb.ORDER_RATING, 0),
                    (key, source) -> source.file.equals("bundle.fb2") ? FIRST_ISBN : "9780765397522");
            List<CatalogSearch.Hit> hits = pages.next(3);
            assertEquals(2, hits.size());
            CatalogSearch.Hit bundled = hits.stream().filter(hit -> hit.workIsCollection).findFirst().get();
            CatalogSearch.Hit standalone = hits.stream().filter(hit -> !hit.workIsCollection).findFirst().get();
            assertNotEquals(bundled.workKey, standalone.workKey);
            assertEquals(2, bundled.collection.contents.size());
            BookMetadataHints.CoverIdentity art = BookMetadataHints.cover(bundled.book, "", bundled.collection);
            assertEquals(253933, art.fantlabEdition);
            assertNotEquals(key(standalone.book, "", null), key(bundled.book, "", bundled.collection));
            assertEquals(key(bundled.book, FIRST_ISBN, null), key(bundled.book, "", bundled.collection));

            CollectionMetadata metadata = CollectionMetadata.forEdition(bundled.collection);
            CatalogDb.Rating rating = BookRatings.collectionRating(bundle, metadata, metadata.parse(
                    json(metadata, FIRST_ISBN, "Collection synopsis", "4.25", 88)), 1);
            database.saveRating("fixture", rating);
            assertNull(database.rating("fixture", work));
            assertEquals(8.5, database.rating("fixture", bundle).score, 0.0001);
            assertTrue(BookCardDialog.ratingLabel(rating).contains("/5"));
            assertTrue(BookCardDialog.ratingLabel(rating).contains("Литрес"));

            Bitmap fixture = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888);
            try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
                BookCardDialog card = new BookCardDialog(controller.get(), Appearance.resolve(controller.get()),
                        (b, done) -> {}, (b, progress, done) -> {
                            done.accept("Collection synopsis", null);
                            return () -> {};
                        }, (b, number, done) -> {}, (b, fetch, done) -> {
                            done.accept(rating, null);
                            return () -> {};
                        }, author -> {}, (b, format) -> {}, false, () -> {},
                        (title, author, isbn, language, hints, identity, network, done) -> {
                            assertEquals(art.key, identity.key);
                            assertTrue(network);
                            done.loaded(fixture);
                            return new BookCovers.Request();
                        });
                card.show(bundled.book, new BookCardDialog.WorkChoices(bundled.workTitle,
                        Collections.emptyList(), FIRST_ISBN, Collections.emptyList(),
                        String.join(" · ", bundled.collection.contents)));
                Object screen = ReflectionHelpers.getField(card, "active");
                assertNotNull(((ImageView) ReflectionHelpers.getField(screen, "cover")).getDrawable());
                assertTrue(((TextView) ReflectionHelpers.getField(screen, "ratingScore")).getText().toString().contains("/5"));
                assertTrue(((View) ReflectionHelpers.getField(screen, "annotationToggle")).performClick());
                assertEquals("Collection synopsis", ((TextView) ReflectionHelpers.getField(screen, "annotationText"))
                        .getText().toString());
                card.close();
            }
        }
    }

    @Test public void coverSourcesAreUniqueForSevenBooksAndTwoOmnibusEditions() {
        String[] titles = {"Отказ всех систем", "Искусственное состояние", "Нестандартный протокол",
                "Стратегия отхода", "Сетевой эффект", "Телеметрия беглецов", "Коллапс системы"};
        Set<String> keys = new HashSet<>();
        for (String title : titles) {
            Inpx.Book book = book(title, "file.fb2");
            BookMetadataHints.CoverIdentity art = BookMetadataHints.cover(book, "", null);
            assertTrue(title, art.known());
            assertFalse(art.collection);
            assertTrue(keys.add(key(book, "", null)));
        }
        Inpx.Book bundle = book("Отказ всех систем [сборник litres]", "bundle.fb2");
        assertTrue(keys.add(key(bundle, "", null)));
        Inpx.Book second = book("Стратегия отхода [сборник litres]", "second.fb2");
        assertTrue(keys.add(key(second, "", null)));
        assertNull(SeriesOrder.seriesStartCandidate(book("Дневники Киллербота", "anchor.fb2"),
                book("Нестандартный протокол", "third.fb2"), FIRST_ISBN));
    }

    @Test public void descriptionFallsBackOnlyToMatchingEditionAndNeverBorrowsAWorkRating() throws Exception {
        Inpx.Book book = book("Отказ всех систем (сборник)", "bundle.fb2");
        CollectionMetadata first = CollectionMetadata.forEdition(SeriesOrder.confirmedCollection(book, ""));
        assertNull(first.parse(json(first, SECOND_ISBN, "Different book", "4.9", 700)));
        assertNull(first.parse(json(first, FIRST_ISBN, "No votes", "4.9", 0)).score);
        assertNull(first.parse(json(first, FIRST_ISBN, "Bad scale", "8.0", 3)).score);
        assertNull(BookRatings.collectionRating(book, first, null, 1).score);
        BookAnnotationProvider.Result primary = BookAnnotationProvider.lookupCollection(first,
                () -> first.parse(json(first, FIRST_ISBN, "Both stories", "4.2", 7)),
                endpoint -> { throw new AssertionError("Unexpected fallback"); });
        assertEquals("Both stories", primary.text);
        assertEquals("Литрес", primary.source);
        BookAnnotationProvider.Result fallback = BookAnnotationProvider.lookupCollection(first, () -> null,
                endpoint -> {
                    assertEquals("https://api.fantlab.ru/edition/253933", endpoint);
                    return fantlab(FIRST_ISBN);
                });
        assertEquals("Edition contents", fallback.text);
        assertNull(BookAnnotationProvider.lookupCollection(first, () -> null, endpoint -> fantlab(SECOND_ISBN)));
    }

    private static JSONObject fantlab(String isbn) {
        try {
            return new JSONObject().put("edition_id", 253933).put("isbns", new JSONArray().put(isbn))
                    .put("description", "<p>Edition contents</p>");
        } catch (org.json.JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String key(Inpx.Book book, String isbn, SeriesOrder.CollectionEdition edition) {
        return new BookCovers.Query(book.title, book.author, isbn, book.language, Collections.emptyList(),
                Collections.emptyList(), "", BookMetadataHints.cover(book, isbn, edition)).workKey();
    }

    private static String json(CollectionMetadata source, String isbn, String description, String rating, long votes) {
        return "<script type=\"application/ld+json\">{\"@type\":\"Book\",\"url\":\"" + source.url
                + "\",\"isbn\":\"" + isbn + "\",\"description\":\"" + description
                + "\",\"aggregateRating\":{\"ratingValue\":\"" + rating + "\",\"reviewCount\":" + votes + "}}</script>";
    }

    private static Inpx.Book book(String title, String file) {
        return new Inpx.Book(title, "Уэллс Марта", "Дневники КиллерБота", "sf", "ru", "fixture.zip", file, 100);
    }
}
