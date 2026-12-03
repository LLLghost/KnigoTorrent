package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class ShelfFiles {
    static final class Item {
        final Uri uri;
        final String name;
        final String mime;
        final String coverTitle;
        final String author;
        final String language;
        final String group;
        final String groupTitle;
        final int track;

        Item(Uri uri, String name, String mime, String coverTitle, String author, String language,
             String group, String groupTitle, int track) {
            this.uri = uri;
            this.name = clean(name);
            String type = clean(mime);
            this.mime = type.isEmpty() ? BookMedia.mime(BookMedia.extension(this.name)) : type;
            this.coverTitle = clean(coverTitle);
            this.author = clean(author);
            this.language = clean(language);
            this.group = clean(group);
            this.groupTitle = clean(groupTitle);
            this.track = track;
        }

        String displayName() {
            return name.isEmpty() ? UiLanguage.text(R.string.shelf_unnamed_book) : name;
        }

        boolean audio() {
            return mime.startsWith("audio/");
        }
    }

    private ShelfFiles() {}

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("downloads-v2", Context.MODE_PRIVATE);
    }

    static synchronized void record(Context context, Uri uri, String name, String mime) {
        record(context, uri, name, mime, "", "", "");
    }

    static synchronized void record(Context context, Uri uri, String name, String mime,
                                    String coverTitle, String author, String language) {
        if (!content(uri)) return;
        List<Item> current = items(context);
        Item previous = null;
        for (Item item : current) {
            if (uri.equals(item.uri)) {
                previous = item;
                break;
            }
        }
        current.removeIf(item -> uri.equals(item.uri));
        boolean suppliedCover = !clean(coverTitle).isEmpty() && !clean(author).isEmpty();
        current.add(0, new Item(uri, name, mime,
                suppliedCover || previous == null ? coverTitle : previous.coverTitle,
                suppliedCover || previous == null ? author : previous.author,
                suppliedCover || previous == null ? language : previous.language,
                previous == null ? "" : previous.group, previous == null ? "" : previous.groupTitle,
                previous == null ? 0 : previous.track));
        write(context, current);
    }

    static synchronized void forget(Context context, Uri uri) {
        forgetAll(context, Collections.singleton(uri));
    }

    static synchronized void recordGroup(Context context, List<Uri> uris, List<String> names,
                                         List<String> mimes, String title, String author, String language) {
        recordGroup(context, uris, names, mimes, title, title, author, language);
    }

    static synchronized void recordGroup(Context context, List<Uri> uris, List<String> names,
                                         List<String> mimes, String title, String coverTitle,
                                         String author, String language) {
        if (uris.size() != names.size() || uris.size() != mimes.size()) return;
        String group = "";
        List<Item> tracks = new ArrayList<>();
        Set<Uri> used = new HashSet<>();
        for (int i = 0; i < uris.size(); i++) {
            Uri uri = uris.get(i);
            if (!content(uri) || !used.add(uri)) continue;
            if (group.isEmpty()) group = uri.toString();
            tracks.add(new Item(uri, names.get(i), mimes.get(i), coverTitle, author, language,
                    group, title, tracks.size() + 1));
        }
        if (tracks.isEmpty()) return;
        List<Item> current = items(context);
        current.removeIf(item -> used.contains(item.uri));
        current.addAll(0, tracks);
        write(context, current);
    }

    static synchronized void forgetAll(Context context, Collection<Uri> uris) {
        List<Item> current = items(context);
        Set<Uri> removed = new HashSet<>(uris);
        current.removeIf(item -> removed.contains(item.uri));
        write(context, current);
    }

    private static void write(Context context, List<Item> current) {
        JSONArray out = new JSONArray();
        try {
            for (Item item : current) {
                JSONObject row = new JSONObject().put("uri", item.uri.toString())
                        .put("name", item.name).put("mime", item.mime);
                if (!item.coverTitle.isEmpty()) row.put("coverTitle", item.coverTitle);
                if (!item.author.isEmpty()) row.put("author", item.author);
                if (!item.language.isEmpty()) row.put("language", item.language);
                if (!item.group.isEmpty()) {
                    row.put("group", item.group).put("groupTitle", item.groupTitle).put("track", item.track);
                }
                out.put(row);
            }
            preferences(context).edit().putString("files", out.toString()).apply();
        } catch (JSONException ignored) {
            // The public file still exists if updating the in-app shelf fails.
        }
    }

    static synchronized List<Item> items(Context context) {
        List<Item> out = new ArrayList<>();
        try {
            JSONArray data = new JSONArray(preferences(context).getString("files", "[]"));
            for (int i = 0; i < data.length(); i++) {
                JSONObject row = data.optJSONObject(i);
                if (row == null) continue;
                Uri uri = Uri.parse(row.optString("uri"));
                if (content(uri)) {
                    out.add(new Item(uri, row.optString("name"), row.optString("mime"),
                            row.optString("coverTitle"), row.optString("author"), row.optString("language"),
                            row.optString("group"), row.optString("groupTitle"), row.optInt("track")));
                }
            }
        } catch (JSONException ignored) {
            // The files remain in Android's storage if the shelf record is unreadable.
        }
        return out;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean content(Uri uri) {
        return uri != null && "content".equals(uri.getScheme());
    }
}
