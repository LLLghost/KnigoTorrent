package ru.knigotor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class UiCopyTest {
    @Test public void showsRussianNumberFormsInTheCatalog() {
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
