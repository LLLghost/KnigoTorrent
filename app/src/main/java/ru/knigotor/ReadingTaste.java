package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Small, device-local genre history; no names, URIs, sources or book files are retained. */
final class ReadingTaste {
    private static final String STORE = "reading-taste-v1";
    private static final String HISTORY = "history";
    private static final int MAX_WORKS = 200;
    private static final int MAX_GENRES = 16;
    private static final int MAX_GENRE_CHARS = 80;
    private static final int MAX_RAW_CHARS = 8192;
    private static final int MAX_WORK_KEY_CHARS = 8192;
    private static final int MAX_STORED_CHARS = 400_000;
    private static final Pattern GENRE_CODE = Pattern.compile("[\\p{L}\\p{N}_-]+");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private ReadingTaste() {}

    /** Records the first successful download of a work in the retained history. */
    static synchronized void record(Context context, String workKey, String rawGenres) {
        if (workKey == null || workKey.isEmpty() || workKey.length() > MAX_WORK_KEY_CHARS) return;
        Set<String> genres = genres(rawGenres);
        if (genres.isEmpty()) return;
        String key = fingerprint(workKey);
        SharedPreferences prefs = settings(context);
        Map<String, Set<String>> history = read(prefs);
        // A repeat download (another file format, source or copy) does not bump recency.
        if (history.containsKey(key)) return;
        history.put(key, genres);
        while (history.size() > MAX_WORKS) history.remove(history.keySet().iterator().next());
        JSONArray data = new JSONArray();
        for (Map.Entry<String, Set<String>> item : history.entrySet()) {
            data.put(new JSONArray().put(item.getKey()).put(new JSONArray(item.getValue())));
        }
        prefs.edit().putString(HISTORY, data.toString()).apply();
    }

    static synchronized Map<String, Integer> weights(Context context) {
        Map<String, Integer> result = new LinkedHashMap<>();
        List<Set<String>> history = new ArrayList<>(read(settings(context)).values());
        for (int index = history.size() - 1; index >= 0; index--) {
            int age = history.size() - 1 - index;
            int weight = age < 20 ? 3 : age < 70 ? 2 : 1;
            for (String genre : history.get(index)) result.merge(genre, weight, Integer::sum);
        }
        return Collections.unmodifiableMap(result);
    }

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    private static Map<String, Set<String>> read(SharedPreferences prefs) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        try {
            String raw = prefs.getString(HISTORY, "[]");
            if (raw == null || raw.length() > MAX_STORED_CHARS) return result;
            JSONArray data = new JSONArray(raw);
            for (int index = Math.max(0, data.length() - MAX_WORKS); index < data.length(); index++) {
                JSONArray row = data.optJSONArray(index);
                if (row == null) continue;
                String key = row.optString(0);
                JSONArray codes = row.optJSONArray(1);
                if (key.length() != 64 || codes == null) continue;
                Set<String> genres = new LinkedHashSet<>();
                for (int i = 0; i < Math.min(codes.length(), MAX_GENRES); i++) {
                    addGenre(genres, codes.optString(i));
                }
                if (!genres.isEmpty()) result.putIfAbsent(key, genres);
            }
        } catch (JSONException | ClassCastException malformed) {
            // Corruption must not stop downloads or the Discover screen.
        }
        return result;
    }

    private static Set<String> genres(String raw) {
        if (raw == null || raw.length() > MAX_RAW_CHARS) return Collections.emptySet();
        Set<String> result = new LinkedHashSet<>();
        for (String code : raw.split(":")) {
            addGenre(result, code);
            if (result.size() >= MAX_GENRES) break;
        }
        return result;
    }

    private static void addGenre(Set<String> result, String raw) {
        String genre = CatalogDb.filterCode(raw);
        if (genre.length() > MAX_GENRE_CHARS || !GENRE_CODE.matcher(genre).matches()
                || "unknown".equals(genre)) return;
        result.add(genre);
    }

    private static String fingerprint(String workKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(workKey.getBytes(StandardCharsets.UTF_8));
            char[] chars = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int bits = digest[i] & 255;
                chars[2 * i] = HEX[bits >>> 4];
                chars[2 * i + 1] = HEX[bits & 15];
            }
            return new String(chars);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
