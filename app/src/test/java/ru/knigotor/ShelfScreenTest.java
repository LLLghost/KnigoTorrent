package ru.knigotor;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ShelfScreenTest {
    @Test public void searchRowFocusesEditorAndDisappearsWhenLastEntryIsForgotten() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        UiLanguage.setPreference(activity, UiLanguage.RUSSIAN);
        activity.getSharedPreferences("downloads-v2", Activity.MODE_PRIVATE).edit().clear().commit();
        Uri book = Uri.parse("content://synthetic.shelf/book");
        ShelfFiles.record(activity, book, "Пробная книга.epub", "application/epub+zip");
        LinearLayout parent = new LinearLayout(activity);
        parent.setOrientation(LinearLayout.VERTICAL);
        activity.setContentView(parent);
        ShelfScreen shelf = new ShelfScreen(activity, Appearance.resolve(activity), (uri, mime) -> {}, () -> {});
        shelf.render(parent);

        EditText search = firstEditor(parent);
        assertNotNull(search);
        assertTrue(((View) search.getParent()).performClick());
        assertTrue(search.hasFocus());

        View action = findAction(parent);
        assertNotNull(action);
        assertTrue(action.performClick());
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog);
        ListView items = dialog.getListView();
        assertTrue(items.performItemClick(items.getChildAt(1), 1, items.getItemIdAtPosition(1)));

        assertEquals(0, ShelfFiles.items(activity).size());
        assertNull(firstEditor(parent));
        assertNotNull(findText(parent, "Здесь будут скачанные книги"));
        shelf.close();
    }

    @Test public void englishShelfLabelsDoNotTranslateDownloadedFileNameOrCachePalette() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        activity.getSharedPreferences("downloads-v2", Activity.MODE_PRIVATE).edit().clear().commit();
        Uri book = Uri.parse("content://synthetic.shelf/translated-label");
        ShelfFiles.record(activity, book, "Пробная книга.epub", "application/epub+zip");
        ShelfFiles.Item item = ShelfFiles.items(activity).get(0);
        ShelfFiles.Item unnamed = new ShelfFiles.Item(book, "", "", "", "", "", "", "", 0);

        UiLanguage.setPreference(activity, UiLanguage.RUSSIAN);
        assertEquals("Хвойная", Appearance.paletteName(0));
        assertEquals("Книга", unnamed.displayName());

        UiLanguage.setPreference(activity, UiLanguage.ENGLISH);
        LinearLayout parent = new LinearLayout(activity);
        parent.setOrientation(LinearLayout.VERTICAL);
        activity.setContentView(parent);
        ShelfScreen shelf = new ShelfScreen(activity, Appearance.resolve(activity), (uri, mime) -> {}, () -> {});
        try {
            shelf.render(parent);
            assertEquals("Search shelf", firstEditor(parent).getHint());
            assertEquals("Пробная книга.epub", item.displayName());
            assertEquals("Book", unnamed.displayName());
            assertEquals("Pine", Appearance.paletteName(0));
        } finally {
            shelf.close();
        }
    }

    @Test public void audioShelfFindsLaterTrackAndOpensTheChosenChapter() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        UiLanguage.setPreference(activity, UiLanguage.RUSSIAN);
        activity.getSharedPreferences("downloads-v2", Activity.MODE_PRIVATE).edit().clear().commit();
        Uri first = Uri.parse("content://synthetic.shelf/first-track");
        Uri second = Uri.parse("content://synthetic.shelf/second-track");
        ShelfFiles.recordGroup(activity, Arrays.asList(first, second),
                Arrays.asList("01 Начало.mp3", "02 Тёмный лес.mp3"),
                Arrays.asList("audio/mpeg", "audio/mpeg"),
                "Пробный сборник", "Тестов", "ru");
        ShelfFiles.record(activity, Uri.parse("content://synthetic.shelf/text"),
                "Тёмный лес.epub", "application/epub+zip");
        LinearLayout parent = new LinearLayout(activity);
        parent.setOrientation(LinearLayout.VERTICAL);
        activity.setContentView(parent);
        AtomicReference<Uri> opened = new AtomicReference<>();
        ShelfScreen shelf = new ShelfScreen(activity, Appearance.resolve(activity),
                (uri, mime) -> opened.set(uri), () -> {});
        try {
            shelf.render(parent);
            EditText search = firstEditor(parent);
            assertNotNull(search);
            assertTrue(findText(parent, UiLanguage.text(R.string.shelf_audio)).performClick());
            search.setText("темный тестов");
            TextView title = findText(parent, "Пробный сборник");
            assertNotNull(title);
            assertNull(findText(parent, "Тёмный лес"));
            assertTrue(((View) title.getParent()).performClick());
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(dialog);
            ListView tracks = dialog.getListView();
            assertEquals("01 Начало.mp3", tracks.getItemAtPosition(0).toString());
            assertEquals("02 Тёмный лес.mp3", tracks.getItemAtPosition(1).toString());
            assertTrue(tracks.performItemClick(tracks.getChildAt(1), 1, tracks.getItemIdAtPosition(1)));
            assertEquals(second, opened.get());

            search.setText("неизвестная глава");
            assertNotNull(findText(parent, UiLanguage.text(R.string.shelf_no_results)));
            View clear = findDescription(parent, UiLanguage.text(R.string.shelf_search_clear));
            assertNotNull(clear);
            assertTrue(clear.performClick());
            assertEquals("", search.getText().toString());
            assertNotNull(findText(parent, "Пробный сборник"));
            assertFalse(clear.isShown());
        } finally {
            shelf.close();
        }
    }

    private static View findDescription(View view, String description) {
        if (description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = findDescription(group.getChildAt(i), description);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static EditText firstEditor(View view) {
        if (view instanceof EditText) return (EditText) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText result = firstEditor(group.getChildAt(i));
                if (result != null) return result;
            }
        }
        return null;
    }

    private static View findAction(View view) {
        CharSequence label = view.getContentDescription();
        if (label != null && label.toString().startsWith("Действия:")) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = findAction(group.getChildAt(i));
                if (result != null) return result;
            }
        }
        return null;
    }

    private static TextView findText(View view, String text) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return (TextView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView result = findText(group.getChildAt(i), text);
                if (result != null) return result;
            }
        }
        return null;
    }
}
