package ru.knigotor;

import android.app.Activity;
import android.app.Dialog;
import android.os.Looper;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.OpdsClient;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class NavigationHierarchyTest {
    @Test
    public void cardBackFromASiblingReturnsToTheSeriesThenTheOpeningCard() throws Exception {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            Inpx.Book first = book("First book", "first.fb2");
            Inpx.Book second = book("Second book", "second.fb2");
            Inpx.Book third = book("Third book", "third.fb2");
            BookCardDialog dialog = new BookCardDialog(activity, Appearance.resolve(activity),
                    (book, done) -> {}, (book, progress, done) -> () -> {}, (book, number, done) -> {},
                    (book, fetch, done) -> () -> {}, author -> {}, (book, format) -> {}, false, () -> {});
            dialog.show(first, new BookCardDialog.WorkChoices(first.title, Collections.emptyList(), ""));
            Object openingCard = route(dialog);
            invoke(dialog, "openSeries", new Class<?>[]{openingCard.getClass()}, openingCard);
            Object series = route(dialog);
            invoke(dialog, "follow", new Class<?>[]{openingCard.getClass(), Inpx.Book.class}, openingCard, second);
            Object sibling = route(dialog);
            assertSame(second, get(sibling, "book"));
            invoke(dialog, "openSeries", new Class<?>[]{sibling.getClass()}, sibling);
            assertSame(series, route(dialog));
            invoke(dialog, "follow", new Class<?>[]{openingCard.getClass(), Inpx.Book.class}, openingCard, third);
            assertSame(third, get(route(dialog), "book"));

            cancelActiveDialog(dialog); // the same OnCancelListener used by hardware Back
            assertSame(series, route(dialog));
            cancelActiveDialog(dialog);
            assertSame(openingCard, route(dialog));
            cancelActiveDialog(dialog);
            assertNull(get(dialog, "active"));
        }
    }

    @Test
    public void backingOutOfAnAuthorRestoresSearchScopeFiltersAndQuery() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            set(activity, "catalogSize", 1L);
            set(activity, "filterLanguage", "ru");
            set(activity, "filterGenre", "sf");
            set(activity, "excludedGenres", Collections.singleton("history"));
            set(activity, "scopeId", "test-source");
            set(activity, "mediaFilter", 1);
            EditText search = (EditText) get(activity, "search");
            search.setText("A book");
            invoke(activity, "showAuthor", new Class<?>[]{String.class}, "First author");
            assertEquals("", search.getText().toString());
            assertEquals("First author", get(activity, "authorFilter"));
            search.setText("Nested author query");
            invoke(activity, "showAuthor", new Class<?>[]{String.class}, "Second author");
            set(activity, "filterLanguage", "en");
            set(activity, "scopeId", "other-source");
            activity.onBackPressed();
            assertEquals("Nested author query", search.getText().toString());
            assertEquals("First author", get(activity, "authorFilter"));
            activity.onBackPressed();
            assertEquals("A book", search.getText().toString());
            assertEquals("", get(activity, "authorFilter"));
            assertEquals("ru", get(activity, "filterLanguage"));
            assertEquals("sf", get(activity, "filterGenre"));
            assertEquals(Set.of("history"), get(activity, "excludedGenres"));
            assertEquals("test-source", get(activity, "scopeId"));
            assertEquals(1, get(activity, "mediaFilter"));
            activity.onBackPressed();
            assertEquals("", search.getText().toString());
            assertEquals("test-source", get(activity, "scopeId"));
        }
    }

    @Test
    public void explicitTabSwitchDoesNotMakeThePreviouslySelectedTabItsParent() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            ((LinearLayout) get(activity, "navigation")).getChildAt(1).performClick();
            ((LinearLayout) get(activity, "navigation")).getChildAt(2).performClick();
            activity.onBackPressed();
            assertEquals(0, get(activity, "tab"));
        }
    }

    @Test
    public void discoveryDrillDownReturnsToDiscoveryAndRestoresPreviousCatalogQuery() throws Exception {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            EditText search = (EditText) get(activity, "search");
            search.setText("Earlier catalog query");
            ((LinearLayout) get(activity, "navigation")).getChildAt(1).performClick();
            invoke(activity, "goCatalog", new Class<?>[]{String.class, int.class, String.class, Integer.class, boolean.class},
                    "Book from Discover", 0, null, null, false);
            assertEquals(0, get(activity, "tab"));
            assertEquals("Book from Discover", search.getText().toString());
            activity.onBackPressed();
            assertEquals(1, get(activity, "tab"));
            assertEquals("Earlier catalog query", search.getText().toString());
        }
    }

    @Test
    public void opdsBackFromASecondSearchReturnsToItsSectionNotTheFirstSearch() throws Exception {
        try (ActivityController<OpdsActivity> controller = Robolectric.buildActivity(OpdsActivity.class).setup()) {
            OpdsActivity activity = controller.get();
            openOpdsPage(activity, "https://books.example/", "Catalog", false);
            Object catalog = get(activity, "page");
            openOpdsPage(activity, "https://books.example/section", "Section", true);
            Object section = get(activity, "page");
            opdsSearch(activity, "https://books.example/search?q=first", "First results");
            opdsSearch(activity, "https://books.example/search?q=second", "Second results");
            activity.onBackPressed();
            assertSame(section, get(activity, "page"));
            activity.onBackPressed();
            assertSame(catalog, get(activity, "page"));
        }
    }

    private static Inpx.Book book(String title, String file) {
        return new Inpx.Book(title, "Author", "Shared series", "sf", "en", "archive.zip", file, 12);
    }

    private static void openOpdsPage(OpdsActivity activity, String address, String title, boolean nested) throws Exception {
        invoke(activity, "accept", new Class<?>[]{URI.class, String.class, boolean.class, OpdsClient.Feed.class},
                URI.create(address), title, nested, feed(address, title));
    }

    private static void opdsSearch(OpdsActivity activity, String address, String title) throws Exception {
        Class<?> result = Class.forName("ru.knigotor.OpdsActivity$SearchResult");
        Constructor<?> constructor = result.getDeclaredConstructor(URI.class, OpdsClient.Feed.class);
        constructor.setAccessible(true);
        invoke(activity, "acceptSearch", new Class<?>[]{result}, constructor.newInstance(URI.create(address), feed(address, title)));
    }

    private static OpdsClient.Feed feed(String address, String title) throws Exception {
        Constructor<OpdsClient.Feed> constructor = OpdsClient.Feed.class.getDeclaredConstructor(
                URI.class, String.class, List.class, OpdsClient.Link.class, OpdsClient.Link.class);
        constructor.setAccessible(true);
        return constructor.newInstance(URI.create(address), title, Collections.emptyList(), null, null);
    }

    private static Object route(BookCardDialog dialog) throws Exception {
        return get(get(dialog, "active"), "route");
    }

    private static void cancelActiveDialog(BookCardDialog dialog) throws Exception {
        ((Dialog) get(get(dialog, "active"), "dialog")).cancel();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static Object invoke(Object owner, String name, Class<?>[] parameterTypes, Object... arguments) throws Exception {
        Method method = owner.getClass().getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        return method.invoke(owner, arguments);
    }

    private static Object get(Object owner, String name) throws Exception {
        return field(owner, name).get(owner);
    }

    private static void set(Object owner, String name, Object value) throws Exception {
        field(owner, name).set(owner, value);
    }

    private static Field field(Object owner, String name) throws Exception {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(name);
    }
}
