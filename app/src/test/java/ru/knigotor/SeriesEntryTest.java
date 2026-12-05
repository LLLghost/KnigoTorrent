package ru.knigotor;

import android.app.Activity;
import android.view.View;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SeriesEntryTest {
    @Test public void seriesNameCanLeadToBookOneWithoutReclassifyingItOrASpecifiedOmnibus() {
        Inpx.Book title = book("Дневники Киллербота");
        Inpx.Book first = book("Отказ всех систем");
        Inpx.Book third = book("Нестандартный протокол");
        Inpx.Book collection = book("Отказ всех систем (сборник)");
        assertTrue(SeriesOrder.isSeriesPlaceholder(title, ""));
        assertFalse(SeriesOrder.isSeriesPlaceholder(title, "9785041758325"));
        assertFalse(SeriesOrder.isSeriesPlaceholder(book("Дневники Киллербота (сборник)"), ""));
        assertFalse(SeriesOrder.isSeriesPlaceholder(first, ""));
        assertEquals(1, SeriesOrder.seriesStartCandidate(title, first, "").intValue());
        assertEquals(3, SeriesOrder.seriesStartCandidate(title, third, "").intValue());
        assertNull(SeriesOrder.seriesStartCandidate(title, first, "9785041052386"));
        assertNull(SeriesOrder.seriesStartCandidate(title, collection, ""));
        assertNotNull(SeriesOrder.confirmedCollection(book("Стратегия отхода"), "9785041137878"));
        assertEquals("https://fantlab.ru/work912136", SeriesOrder.previewFantlabWorkUrl(first));
        assertTrue(SeriesOrder.previewTitleAliases(collection).isEmpty());
        assertEquals(0, SeriesOrder.knownBookNumber(first, ""));
    }

    @Test public void clarifyChecksTheFileEvenAfterAWorkDescriptionWasShown() throws Exception {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            Inpx.Book first = book("Отказ всех систем");
            AtomicInteger descriptions = new AtomicInteger();
            AtomicInteger editions = new AtomicInteger();
            BookCardDialog dialog = new BookCardDialog(activity, Appearance.resolve(activity),
                    (book, done) -> {},
                    (book, progress, done) -> {
                        descriptions.incrementAndGet();
                        done.accept(UiLanguage.text(R.string.annotation_work_preview) + "\n\nA work description", null);
                        return () -> {};
                    }, (book, number, done) -> {},
                    (book, fetch, done) -> {
                        done.accept(new CatalogDb.Rating(book.archive, book.file, null, 0, "edition", "", 1), null);
                        return () -> {};
                    }, author -> {}, (book, format) -> {}, false, () -> {});
            dialog.setEditionLookup((book, done) -> {
                editions.incrementAndGet();
                done.accept(false, UiLanguage.text(R.string.series_edition_unconfirmed));
                return () -> {};
            });
            dialog.show(first, new BookCardDialog.WorkChoices(first.title, Collections.emptyList(), ""));
            Object card = field(dialog, "active");
            ((View) field(card, "annotationToggle")).performClick();
            assertEquals(1, descriptions.get());
            assertTrue(((View) field(card, "ratingButton")).performClick());
            assertEquals(1, editions.get());
            assertEquals(1, descriptions.get());
            assertEquals(UiLanguage.text(R.string.series_edition_unconfirmed),
                    ((TextView) field(card, "ratingError")).getText().toString());
            dialog.close();
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static Inpx.Book book(String title) {
        return new Inpx.Book(title, "Уэллс Марта", "Дневники Киллербота", "sf", "ru",
                "sample.zip", title + ".fb2", 12);
    }
}
