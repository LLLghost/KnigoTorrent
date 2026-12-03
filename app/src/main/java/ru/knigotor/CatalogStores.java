package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;

final class CatalogStores {
    private static final Map<String, CatalogDb> DATABASES = new HashMap<>();

    private CatalogStores() {}

    static synchronized CatalogDb open(Context context, String key) {
        Context app = context.getApplicationContext();
        SharedPreferences library = app.getSharedPreferences("library", Context.MODE_PRIVATE);
        String legacy = library.getString("database-v1-source", null);
        String name = key.equals(legacy) ? "book-catalog.db" : "catalog-" + key + ".db";
        return DATABASES.computeIfAbsent(name, file -> new CatalogDb(app, file));
    }

    static void recordKey(Context context, String id, String key) {
        keys(context).edit().putString(id, key).apply();
    }

    static String indexedKey(Context context, SourceRegistry.Source source) {
        return keys(context).getString(source.id, source.id.matches("[a-f0-9]{40}") ? source.id : null);
    }

    private static SharedPreferences keys(Context context) {
        return context.getSharedPreferences("indexed-keys-v21", Context.MODE_PRIVATE);
    }
}
