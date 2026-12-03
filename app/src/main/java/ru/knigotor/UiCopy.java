package ru.knigotor;

import java.text.NumberFormat;
import java.util.Locale;

final class UiCopy {
    static final String RAR_DESCRIPTION = "Описание из RAR доступно только в сборке с поддержкой RAR.";
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru");

    private UiCopy() {}

    static String catalogCount(long count) {
        return NumberFormat.getIntegerInstance(RUSSIAN).format(count) + " "
                + plural(count, "запись", "записи", "записей");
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

    private static String plural(long value, String one, String few, String many) {
        long tens = value % 100;
        long ones = value % 10;
        if (tens >= 11 && tens <= 14) return many;
        if (ones == 1) return one;
        return ones >= 2 && ones <= 4 ? few : many;
    }
}
