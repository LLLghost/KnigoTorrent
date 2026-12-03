package ru.knigotor;

import java.text.NumberFormat;
import java.util.Locale;

final class UiCopy {
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru");

    private UiCopy() {}

    static String catalogCount(long count) {
        String number = NumberFormat.getIntegerInstance(UiLanguage.locale()).format(count);
        // Keep the final two digits for plural rules if the SQLite count exceeds int.
        int quantity = count <= Integer.MAX_VALUE ? (int) count : 100 + (int) (count % 100);
        return UiLanguage.quantity(R.plurals.main_catalog_entries, quantity, number);
    }

    static String searchKey(String value) {
        return value.trim().toLowerCase(RUSSIAN).replace('ё', 'е');
    }

    static boolean matchesAll(String query, String candidate) {
        if (query.isEmpty()) return true;
        String normalized = searchKey(candidate);
        for (String token : query.split("\\s+")) {
            if (!normalized.contains(token)) return false;
        }
        return true;
    }

}
