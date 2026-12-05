package ru.knigotor;

import android.app.Activity;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;

import static org.junit.Assert.*;
import static ru.knigotor.UiLanguage.text;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public final class SeriesScreenTest {
    @Test public void opensThirdThenReopensSeriesWithoutHighlightingAnyBookAndLoadsVisibleCovers() {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        Inpx.Book first = new Inpx.Book("All Systems Red", "Martha Wells", "The Murderbot Diaries",
                "sf", "en", "fixture.zip", "1.fb2", 123);
        Inpx.Book second = book("Искусственное состояние", "2.fb2");
        Inpx.Book third = book("Нестандартный протокол", "3.fb2");
        List<Inpx.Book> books = Arrays.asList(first, second, third);
        BookCovers.setEnabled(RuntimeEnvironment.getApplication(), false);
        Bitmap fixture = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888);
        List<BookCovers.Callback> requests = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            BookCardDialog card = new BookCardDialog(activity, Appearance.resolve(activity),
                    (book, done) -> done.accept(SeriesOrder.arrange(book, books, null, null, candidate -> candidate.sameBook(first) ? "9780765397539" : "")),
                    (book, progress, done) -> () -> {}, (book, number, done) -> {},
                    (book, fetch, done) -> () -> {}, author -> {}, (book, format) -> {}, false, () -> {},
                    (title, author, isbn, language, hints, identity, allowNetwork, done) -> {
                        assertTrue("A visible series row must not be restricted to cache", allowNetwork);
                        requests.add(done);
                        urls.add(hints.fantlabUrl);
                        return new BookCovers.Request();
                    });
            card.show(first, new BookCardDialog.WorkChoices(first.title, Collections.emptyList(), "9780765397539"));
            openSeries(card);
            Object series = ReflectionHelpers.getField(card, "active");
            BaseAdapter adapter = ReflectionHelpers.getField(series, "adapter");
            ListView list = ReflectionHelpers.getField(series, "list");
            assertEquals(3, adapter.getCount());
            View row = adapter.getView(0, null, list);
            Object cell = row.getTag();
            ImageView image = ReflectionHelpers.getField(cell, "cover");
            BookCovers.Callback stale = requests.get(requests.size() - 1);
            assertNotEquals("", urls.get(urls.size() - 1));

            row = adapter.getView(2, row, list);
            stale.loaded(fixture);
            assertNull("A stale callback may not paint the recycled row", image.getDrawable());
            requests.get(requests.size() - 1).loaded(fixture);
            assertNotNull(image.getDrawable());

            list.performItemClick(row, 2 + list.getHeaderViewsCount(), 2);
            Object thirdCard = ReflectionHelpers.getField(card, "active");
            assertTrue(third.sameBook(ReflectionHelpers.getField(thirdCard, "book")));
            openSeries(card);
            series = ReflectionHelpers.getField(card, "active");
            adapter = ReflectionHelpers.getField(series, "adapter");
            list = ReflectionHelpers.getField(series, "list");
            for (int i = 0; i < adapter.getCount(); i++) {
                ViewGroup bound = (ViewGroup) adapter.getView(i, null, list);
                assertFalse(bound.getContentDescription().toString()
                        .contains(text(R.string.book_series_current_accessibility)));
                assertNull(bound.getChildAt(0).getBackground());
                assertEquals(View.VISIBLE, bound.getChildAt(1).getVisibility());
                assertFalse(containsText(bound, text(R.string.book_current_book)));
            }
            card.close();
        }
    }

    private static void openSeries(BookCardDialog card) {
        Object screen = ReflectionHelpers.getField(card, "active");
        View title = ReflectionHelpers.getField(screen, "seriesTitle");
        View link = (View) title.getParent().getParent();
        assertTrue(link.performClick());
    }

    private static boolean containsText(View view, String text) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), text)) return true;
        }
        return false;
    }

    private static Inpx.Book book(String title, String filename) {
        return new Inpx.Book(title, "Уэллс Марта", "Дневники Киллербота", "sf", "ru", "fixture.zip", filename, 123);
    }
}
