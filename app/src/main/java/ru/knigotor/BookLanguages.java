package ru.knigotor;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;

final class BookLanguages {
    private static final Map<String, String> TWO_LETTER_CODES = twoLetterCodes();

    private BookLanguages() {}

    static String key(String label) {
        String raw = label == null ? "" : label.trim().toLowerCase(Locale.ROOT);
        switch (raw) {
            case "":
            case "und":
            case "unknown":
            case "n/a":
            case "0":
                return "";
            case "russian":
            case "русский":
                return "ru";
            case "english":
            case "английский":
                return "en";
            default:
                String language = Locale.forLanguageTag(raw.replace('_', '-')).getLanguage();
                return language.isEmpty() ? raw : TWO_LETTER_CODES.getOrDefault(language, language);
        }
    }

    private static Map<String, String> twoLetterCodes() {
        Map<String, String> codes = new HashMap<>();
        for (String language : Locale.getISOLanguages()) {
            try {
                codes.put(Locale.forLanguageTag(language).getISO3Language(), language);
            } catch (MissingResourceException unavailable) {
                // Some legacy tags are present only in the Android compatibility list.
            }
        }
        return codes;
    }
}
