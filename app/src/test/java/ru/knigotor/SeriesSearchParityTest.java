package ru.knigotor;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import ru.knigotor.core.Inpx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class SeriesSearchParityTest {
    @Test public void russianSeriesRowResolvesToTheSameVerifiedWorkAsTheDirectBookRow() throws Exception {
        try (org.robolectric.android.controller.ActivityController<MainActivity> controller =
                     Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            try (CatalogDb db = new CatalogDb(activity, null)) {
                String key = "screenshot-fixture";
                Inpx.Book series = book("Дневники Киллербота", "ru", "series.fb2");
                Inpx.Book ambiguous = book("Отказ всех систем", "ru", "unverified.fb2");
                Inpx.Book verified = book("All Systems Red", "en", "book-one.fb2");
                Inpx.Book sequel = book("Искусственное состояние", "ru", "book-two.fb2");
                Inpx.Book omnibus = book("Отказ всех систем (сборник)", "ru", "collection.fb2");
                db.replaceDirect(key, Arrays.asList(series, ambiguous, verified, sequel, omnibus));
                CatalogSearch.Source source = new CatalogSearch.Source("fixture", key, db);
                List<CatalogSearch.Source> sources = Arrays.asList(source);
                CatalogSearch.Pages search = new CatalogSearch.Pages(sources,
                        new CatalogSearch.Query("Дневники Киллербота", "", "", "", Collections.emptySet(),
                                CatalogDb.ORDER_DEFAULT, 0));
                CatalogSearch.Hit row = search.next(20).stream()
                        .filter(hit -> hit.book.sameBook(series)).findFirst().orElseThrow(AssertionError::new);
                CatalogSearch.Hit fromSeries = resolve(activity, sources, source, row.book);
                CatalogSearch.Hit direct = resolve(activity, sources, source, verified);
                assertEquals(verified.file, fromSeries.book.file);
                assertEquals(direct.book.file, fromSeries.book.file);
                assertEquals(direct.workKey, fromSeries.workKey);
                assertEquals(omnibus.file, resolve(activity, sources, source, omnibus).book.file);
                assertEquals(verified.file, resolve(activity, sources, source, ambiguous).book.file);
                List<CatalogSearch.Hit> fromSeriesVariants = CatalogSearch.variants(sources, fromSeries);
                List<CatalogSearch.Hit> directVariants = CatalogSearch.variants(sources, direct);
                assertEquals(directVariants.size(), fromSeriesVariants.size());
                assertEquals(directVariants.get(0).book.file, fromSeriesVariants.get(0).book.file);
                List<CatalogSearch.CollectedEdition> fallback = CatalogSearch.collections(sources, ambiguous, key,
                        (catalog, book) -> null);
                assertNotNull(fallback);
                assertEquals(1, fallback.size());
                assertEquals(2, fallback.get(0).contents.size());
                assertEquals("collection.fb2", fallback.get(0).hits.get(0).book.file);
            }
        }
    }

    private static CatalogSearch.Hit resolve(MainActivity activity, List<CatalogSearch.Source> sources,
                                             CatalogSearch.Source source, Inpx.Book book) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod("seriesStart", List.class, CatalogSearch.Hit.class);
        method.setAccessible(true);
        return (CatalogSearch.Hit) method.invoke(activity, sources, CatalogSearch.hit(source, book, null));
    }

    private static Inpx.Book book(String title, String language, String file) {
        return new Inpx.Book(title, "Уэллс Марта", "Дневники Киллербота", "sf", language,
                "synthetic.zip", file, 12);
    }
}
