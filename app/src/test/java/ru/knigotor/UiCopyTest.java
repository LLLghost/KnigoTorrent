package ru.knigotor;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public final class UiCopyTest {
    @Test public void followsPrimarySystemLocaleUnlessExplicitlyOverridden() {
        assertEquals("ru", UiLanguage.resolve(UiLanguage.SYSTEM, Locale.forLanguageTag("ru-KZ")).getLanguage());
        assertEquals(Locale.ENGLISH, UiLanguage.resolve(UiLanguage.SYSTEM, Locale.FRENCH));
        assertEquals(Locale.ENGLISH, UiLanguage.resolve(UiLanguage.ENGLISH, Locale.forLanguageTag("ru")));
        assertEquals("ru", UiLanguage.resolve(UiLanguage.RUSSIAN, Locale.JAPANESE).getLanguage());
    }

    @Test public void picksRussianForSystemRussianAndEnglishForOtherSystemLanguages() {
        UiLanguage.setPreference(RuntimeEnvironment.getApplication(), UiLanguage.SYSTEM);
        RuntimeEnvironment.setQualifiers("ru-rRU");
        assertEquals("Каталог", UiLanguage.text(R.string.main_catalog));
        RuntimeEnvironment.setQualifiers("fr-rFR");
        assertEquals("Catalog", UiLanguage.text(R.string.main_catalog));
    }

    @Test public void switchesResourcesInTheSameProcess() {
        UiLanguage.setPreference(RuntimeEnvironment.getApplication(), UiLanguage.ENGLISH);
        assertEquals("Catalog", UiLanguage.text(R.string.main_catalog));
        assertEquals("1 entry", UiCopy.catalogCount(1));
        assertEquals("2 entries", UiCopy.catalogCount(2));
        UiLanguage.setPreference(RuntimeEnvironment.getApplication(), UiLanguage.RUSSIAN);
        assertEquals("Каталог", UiLanguage.text(R.string.main_catalog));
        assertEquals("2 записи", UiCopy.catalogCount(2));
        assertEquals("Язык интерфейса", UiLanguage.wrap(RuntimeEnvironment.getApplication())
                .getString(R.string.main_interface_language));
    }

    @Test public void showsRussianNumberFormsInTheCatalog() {
        UiLanguage.setPreference(RuntimeEnvironment.getApplication(), UiLanguage.RUSSIAN);
        assertEquals("0 записей", UiCopy.catalogCount(0));
        assertEquals("1 запись", UiCopy.catalogCount(1));
        assertEquals("2 записи", UiCopy.catalogCount(2));
        assertEquals("11 записей", UiCopy.catalogCount(11));
        assertEquals("14 записей", UiCopy.catalogCount(14));
        assertEquals("21 запись", UiCopy.catalogCount(21));
        assertEquals("34 записи", UiCopy.catalogCount(34));
    }

    @Test public void searchesShelfBySeveralWordsIgnoringCaseAndYo() {
        String item = "Лунный переплёт Мира Лунная";
        assertTrue(UiCopy.matchesAll(UiCopy.searchKey(" ПЕРЕПЛЕТ  мира "), item));
        assertTrue(UiCopy.matchesAll(UiCopy.searchKey(""), item));
        assertFalse(UiCopy.matchesAll(UiCopy.searchKey("переплёт лишнее"), item));
    }
}
