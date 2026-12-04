package ru.knigotor;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import ru.knigotor.core.Inpx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.robolectric.Shadows.shadowOf;
import static ru.knigotor.UiLanguage.text;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BookCardDownloadTest {
    @Test
    public void ambiguousCardRequiresAnExplicitDownloadConfirmation() throws Exception {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            AtomicInteger downloads = new AtomicInteger();
            BookCardDialog dialog = dialog(controller.get());
            Inpx.Book book = book();
            dialog.show(book, new BookCardDialog.WorkChoices(book.title,
                    Collections.singletonList(choice("eng", downloads::incrementAndGet)), ""));
            Object card = field(dialog, "active");
            TextView button = (TextView) field(card, "downloadButton");
            assertEquals(text(R.string.book_view_file_options), button.getText().toString());
            button.performClick();
            Dialog sheet = (Dialog) field(card, "child");
            assertNotNull(find(sheet.getWindow().getDecorView(), text(R.string.book_file_edition_unknown), false));
            find(sheet.getWindow().getDecorView(), text(R.string.book_a11y_download_format, "FB2"), true)
                    .performClick();
            AlertDialog warning = (AlertDialog) field(card, "child");
            assertEquals(0, downloads.get());
            warning.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(0, downloads.get());
            Dialog restored = (Dialog) field(card, "child");
            find(restored.getWindow().getDecorView(), text(R.string.book_a11y_download_format, "FB2"), true)
                    .performClick();
            ((AlertDialog) field(card, "child")).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1, downloads.get());
        }
    }

    @Test
    public void collectionLanguageDoesNotAppearAsAStandaloneLanguage() throws Exception {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            AtomicInteger downloads = new AtomicInteger();
            BookCardDialog dialog = dialog(controller.get());
            Inpx.Book book = book();
            BookCardDialog.LanguageChoice direct = choice("eng", () -> {});
            BookCardDialog.LanguageChoice bundle = choice("rus", downloads::incrementAndGet);
            dialog.show(book, new BookCardDialog.WorkChoices(book.title, Collections.singletonList(direct), "",
                    Collections.singletonList(new BookCardDialog.CollectionChoice(
                            "A synthetic collection", "First story; second story", bundle)), "", true));
            Object card = field(dialog, "active");
            TextView languages = (TextView) field(card, "languages");
            assertEquals(direct.name(), languages.getText().toString());
            assertFalse(((View) languages.getParent()).isClickable());
            TextView button = (TextView) field(card, "downloadButton");
            assertEquals(text(R.string.book_choose_edition), button.getText().toString());
            button.performClick();
            AlertDialog chooser = (AlertDialog) field(card, "child");
            View options = chooser.getWindow().getDecorView();
            View unverified = find(options, text(R.string.book_edition_group_unverified), false);
            View collections = find(options, text(R.string.book_available_in_collections), false);
            assertNotNull(unverified);
            assertNotNull(collections);
            LinearLayout list = (LinearLayout) unverified.getParent();
            View directRow = find(list, direct.name() + ", FB2", true);
            View collectionRow = find(list, "A synthetic collection, " + bundle.name()
                    + ", First story; second story", true);
            assertNotNull(directRow);
            assertNotNull(collectionRow);
            assertEquals(5, list.getChildCount());
            assertEquals(directRow, list.getChildAt(1));
            View sectionDivider = list.getChildAt(2);
            assertNotNull(sectionDivider.getBackground());
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, sectionDivider.getImportantForAccessibility());
            assertEquals(collections, list.getChildAt(3));
            assertEquals(collectionRow, list.getChildAt(4));
            assertEquals(collectionRow, find(list, "First story; second story", false).getParent().getParent());
            collectionRow.performClick();
            Dialog sheet = (Dialog) field(card, "child");
            View content = sheet.getWindow().getDecorView();
            assertNotNull(find(content, text(R.string.book_download_entire_collection), false));
            find(content, text(R.string.book_a11y_download_format, "FB2"), true).performClick();
            assertEquals(1, downloads.get());
        }
    }

    @Test
    public void entriesWithNoDownloadOrSavedFileDoNotAdvertiseActions() throws Exception {
        UiLanguage.initialize(RuntimeEnvironment.getApplication());
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            BookCardDialog dialog = dialog(controller.get());
            Inpx.Book book = book();
            BookCardDialog.LanguageChoice unavailable = new BookCardDialog.LanguageChoice(
                    "eng", Collections.emptyList(), null, null);
            dialog.show(book, new BookCardDialog.WorkChoices(book.title, Collections.singletonList(unavailable), "",
                    Collections.singletonList(new BookCardDialog.CollectionChoice(
                            "A synthetic collection", "First story", unavailable)), "", true));
            Object card = field(dialog, "active");
            TextView button = (TextView) field(card, "downloadButton");
            assertEquals(text(R.string.book_no_download), button.getText().toString());
            assertFalse(button.isEnabled());
            TextView language = (TextView) field(card, "languages");
            assertEquals("—", language.getText().toString());
            assertFalse(((View) language.getParent()).isClickable());
        }
    }

    private static BookCardDialog.LanguageChoice choice(String language, Runnable download) {
        return new BookCardDialog.LanguageChoice(language, Collections.singletonList(
                new BookCardDialog.DownloadChoice("FB2", "fb2", 0, download)), null, null);
    }

    private static Inpx.Book book() {
        return new Inpx.Book("Отказ всех систем", "Марта Уэллс", "", "", "rus", "books.zip", "a.fb2", 999);
    }

    private static BookCardDialog dialog(Activity activity) {
        return new BookCardDialog(activity, Appearance.resolve(activity),
                (book, done) -> {}, (book, progress, done) -> () -> {}, (book, number, done) -> {},
                (book, fetch, done) -> () -> {}, author -> {}, (book, format) -> {}, false, () -> {});
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (NoSuchFieldException ignored) {
                // The view manages its child dialogs in the common screen class.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static View find(View view, String value, boolean contentDescription) {
        CharSequence candidate = contentDescription ? view.getContentDescription()
                : view instanceof TextView ? ((TextView) view).getText() : null;
        if (candidate != null && value.contentEquals(candidate)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), value, contentDescription);
                if (result != null) return result;
            }
        }
        return null;
    }
}
