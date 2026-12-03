package ru.knigotor;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

import java.util.Locale;

/** App UI language. This does not change the language of catalog records or downloads. */
final class UiLanguage {
    static final String SYSTEM = "system";
    static final String ENGLISH = "en";
    static final String RUSSIAN = "ru";
    private static final String PREFERENCES = "ui_language";
    private static final String KEY = "mode";
    private static volatile Application application;
    private static Resources cachedResources;
    private static Configuration cachedConfiguration;
    private static Locale cachedLanguage;

    private UiLanguage() {}

    static synchronized void initialize(Application app) {
        application = app;
        cachedResources = null;
    }

    static String preference(Context context) {
        return normalize(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY, SYSTEM));
    }

    static void setPreference(Context context, String mode) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(KEY, normalize(mode)).apply();
    }

    private static String normalize(String mode) {
        return ENGLISH.equals(mode) || RUSSIAN.equals(mode) ? mode : SYSTEM;
    }

    static Locale resolve(String mode, Locale system) {
        if (RUSSIAN.equals(mode)) return Locale.forLanguageTag(RUSSIAN);
        if (ENGLISH.equals(mode)) return Locale.ENGLISH;
        return system != null && RUSSIAN.equals(system.getLanguage())
                ? Locale.forLanguageTag(RUSSIAN) : Locale.ENGLISH;
    }

    static Locale locale() {
        Application app = application;
        return app == null ? Locale.ENGLISH : effective(app);
    }

    private static Locale effective(Context context) {
        // Read the application's unwrapped system configuration, not an activity override.
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        Configuration config = app.getResources().getConfiguration();
        return resolve(preference(context), config.getLocales().get(0));
    }

    static Context wrap(Context base) {
        return wrap(base, effective(base));
    }

    private static Context wrap(Context base, Locale language) {
        Configuration override = new Configuration();
        override.setLocale(language);
        return base.createConfigurationContext(override);
    }

    private static synchronized Resources resources() {
        Application app = application;
        if (app == null) throw new IllegalStateException("UI language was not initialized");
        Configuration config = app.getResources().getConfiguration();
        Locale language = effective(app);
        if (cachedResources == null || !language.equals(cachedLanguage)
                || !config.equals(cachedConfiguration)) {
            cachedConfiguration = new Configuration(config);
            cachedLanguage = language;
            cachedResources = wrap(app, language).getResources();
        }
        return cachedResources;
    }

    static String text(int id, Object... args) {
        Resources localized = resources();
        return args.length == 0 ? localized.getString(id) : localized.getString(id, args);
    }

    static String quantity(int id, int count, Object... args) {
        Resources localized = resources();
        return args.length == 0 ? localized.getQuantityString(id, count)
                : localized.getQuantityString(id, count, args);
    }
}
