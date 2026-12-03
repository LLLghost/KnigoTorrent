package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import ru.knigotor.core.TorrentCollectionImport;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class SourceRegistry {
    interface PasswordProtection {
        String seal(String sourceId, String password) throws IOException;
        String open(String sourceId, String encrypted) throws IOException;
    }

    static final class Source {
        final String id;
        final String name;
        final List<String> parts;
        final List<String> magnets;
        final List<String> localIndices;
        final String url;
        final String username;
        private final String encryptedPassword;
        private final String legacyPassword;

        Source(String id, String name, List<String> parts, List<String> magnets,
               String url, String username, String encryptedPassword) {
            this(id, name, parts, magnets, Collections.emptyList(), url, username, encryptedPassword, "");
        }

        private Source(String id, String name, List<String> parts, List<String> magnets,
                       List<String> localIndices, String url, String username, String encryptedPassword, String legacyPassword) {
            this.id = id;
            this.name = name;
            this.parts = Collections.unmodifiableList(new ArrayList<>(parts));
            this.magnets = Collections.unmodifiableList(new ArrayList<>(magnets));
            this.localIndices = Collections.unmodifiableList(new ArrayList<>(localIndices));
            this.url = url;
            this.username = username;
            this.encryptedPassword = encryptedPassword;
            this.legacyPassword = legacyPassword;
        }

        boolean opds() {
            return !url.isEmpty();
        }

        Source append(List<String> newParts, List<String> newMagnets, List<String> newIndices, String usedMagnet) {
            LinkedHashSet<String> files = new LinkedHashSet<>(parts);
            files.addAll(newParts);
            LinkedHashSet<String> links = new LinkedHashSet<>(magnets);
            links.addAll(newMagnets);
            links.remove(usedMagnet);
            LinkedHashSet<String> indices = new LinkedHashSet<>(newIndices);
            indices.addAll(localIndices);
            return new Source(id, name, new ArrayList<>(files), new ArrayList<>(links), new ArrayList<>(indices),
                    url, username, encryptedPassword, legacyPassword);
        }

        private Source withEncryptedPassword(String protectedPassword) {
            return new Source(id, name, parts, magnets, localIndices, url, username, protectedPassword, "");
        }

        JSONObject toJson() throws JSONException {
            JSONObject data = new JSONObject().put("id", id).put("name", name)
                    .put("parts", new JSONArray(parts)).put("magnets", new JSONArray(magnets))
                    .put("localIndices", new JSONArray(localIndices))
                    .put("url", url).put("username", username).put("passwordEncrypted", encryptedPassword);
            // Only fromJson can supply a legacy value. Preserve it until its own migration succeeds.
            if (!legacyPassword.isEmpty()) data.put("password", legacyPassword);
            return data;
        }

        static Source fromJson(JSONObject data) throws JSONException {
            return new Source(data.getString("id"), data.getString("name"), strings(data.optJSONArray("parts")),
                    strings(data.optJSONArray("magnets")), strings(data.optJSONArray("localIndices")), data.optString("url"),
                    data.optString("username"), data.optString("passwordEncrypted"), data.optString("password"));
        }
    }

    private final SharedPreferences preferences;
    private final PasswordProtection passwordProtection;
    // A failed commit can still change SharedPreferences in memory. Retry persistence before auth.
    private boolean migrationNotPersisted;

    private static SourceRegistry instance;

    static synchronized SourceRegistry get(Context context) {
        if (instance == null) {
            instance = new SourceRegistry(context.getApplicationContext());
            new Thread(instance::migrateLegacyPasswords, "opds-password-migration").start();
        }
        return instance;
    }

    private SourceRegistry(Context context) {
        this(context.getSharedPreferences("sources-v2", Context.MODE_PRIVATE), new OpdsPasswordStore());
    }

    SourceRegistry(SharedPreferences preferences, PasswordProtection passwordProtection) {
        this.preferences = preferences;
        this.passwordProtection = passwordProtection;
    }

    private static List<String> strings(JSONArray data) throws JSONException {
        if (data == null) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) out.add(data.getString(i));
        return out;
    }

    synchronized List<Source> all() {
        return new ArrayList<>(read().values());
    }

    synchronized Source find(String id) {
        return id == null ? null : read().get(id);
    }

    synchronized void addLegacy(String id, String title) throws IOException {
        Map<String, Source> sources = read();
        if (sources.containsKey(id)) return;
        for (Source source : sources.values()) {
            if (source.parts.contains(id)) return;
        }
        sources.put(id, new Source(id, title, Collections.singletonList(id), Collections.emptyList(), "", "", ""));
        write(sources);
    }

    synchronized List<Source> addBundle(List<TorrentCollectionImport.Source> discovered, String mergeInto)
            throws IOException {
        Map<String, Source> sources = read();
        Map<String, List<TorrentCollectionImport.Source>> groups = new LinkedHashMap<>();
        for (TorrentCollectionImport.Source item : discovered) {
            if (item.meta == null && item.magnet == null && item.localIndex == null) continue;
            String group = mergeInto == null ? value(item.group) : "";
            if (mergeInto == null && group.isEmpty()) group = "#" + item.key;
            groups.computeIfAbsent(group, ignored -> new ArrayList<>()).add(item);
        }
        Source destination = mergeInto == null ? null : sources.get(mergeInto);
        if (mergeInto != null && destination == null) throw new IOException(UiLanguage.text(R.string.source_disconnected));
        List<Source> updated = new ArrayList<>();
        for (Map.Entry<String, List<TorrentCollectionImport.Source>> group : groups.entrySet()) {
            List<String> parts = new ArrayList<>();
            List<String> magnets = new ArrayList<>();
            List<String> indices = new ArrayList<>();
            LinkedHashSet<String> hashes = new LinkedHashSet<>();
            TorrentCollectionImport.Source primary = null;
            TorrentCollectionImport.Source first = group.getValue().get(0);
            TorrentCollectionImport.Source firstMagnet = null;
            for (TorrentCollectionImport.Source item : group.getValue()) {
                if (item.meta != null) {
                    parts.add(item.reference);
                    hashes.add(item.key);
                    if (primary == null || item.meta.totalBytes > primary.meta.totalBytes) primary = item;
                } else if (item.localIndex != null) indices.add(item.reference);
            }
            for (TorrentCollectionImport.Source item : group.getValue()) {
                if (item.magnet != null && hashes.add(item.key)) {
                    magnets.add(item.magnet);
                    if (firstMagnet == null) firstMagnet = item;
                }
            }
            if (destination == null && primary == null && magnets.isEmpty()) continue;
            Source previous = destination;
            String id = primary != null ? primary.meta.key : magnets.isEmpty() ? previous.id : key("magnet", magnets.get(0));
            if (previous == null) previous = sources.get(id);
            String groupName = group.getKey().startsWith("#") || TorrentCollectionImport.isIndividualGroup(group.getKey())
                    ? "" : group.getKey();
            String name = firstMagnet != null && primary == null ? firstMagnet.title : first.title;
            String title = title(groupName, primary == null ? name : primary.title);
            Source source = previous == null ? new Source(id, title, parts, magnets, indices, "", "", "", "")
                    : previous.append(parts, magnets, indices, null);
            sources.put(source.id, source);
            updated.add(source);
        }
        if (!updated.isEmpty()) write(sources);
        return updated;
    }

    synchronized Source addResolved(Source source, String originalMagnet, String metainfoKey) throws IOException {
        Map<String, Source> sources = read();
        Source current = sources.get(source.id);
        if (current == null) throw new IOException(UiLanguage.text(R.string.source_disconnected));
        Source update = current.append(Collections.singletonList(metainfoKey), Collections.emptyList(),
                Collections.emptyList(), originalMagnet);
        sources.put(update.id, update);
        write(sources);
        return update;
    }

    Source addOpds(String name, String address, String username, String password) throws IOException {
        URI endpoint;
        try {
            endpoint = new URI(address.trim());
            String scheme = endpoint.getScheme();
            if (endpoint.getHost() == null || endpoint.getRawUserInfo() != null || endpoint.getFragment() != null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new URISyntaxException("", "");
            }
        } catch (URISyntaxException invalid) {
            throw new IOException(UiLanguage.text(R.string.source_opds_address_required));
        }
        if ((!username.isEmpty() || !password.isEmpty()) && !"https".equalsIgnoreCase(endpoint.getScheme())) {
            throw new IOException(UiLanguage.text(R.string.source_opds_https_required));
        }
        if (username.indexOf(':') >= 0) throw new IOException(UiLanguage.text(R.string.source_opds_username_colon));
        if (username.isEmpty() && !password.isEmpty()) throw new IOException(UiLanguage.text(R.string.source_opds_username_required));
        String url = endpoint.toASCIIString();
        String id = key("opds", url);
        Source source = new Source(id, name.trim().isEmpty() ? endpoint.getHost() : name.trim(),
                Collections.emptyList(), Collections.emptyList(), url, username, passwordProtection.seal(id, password));
        synchronized (this) {
            Map<String, Source> sources = read();
            sources.put(id, source);
            write(sources);
        }
        return source;
    }

    String opdsPassword(String id) throws IOException {
        Source source = find(id);
        if (source == null || !source.opds()) throw new IOException(UiLanguage.text(R.string.source_disconnected));
        if (!source.url.regionMatches(true, 0, "https:", 0, 6)
                && (!source.username.isEmpty() || !source.legacyPassword.isEmpty() || !source.encryptedPassword.isEmpty())) {
            throw new IOException(UiLanguage.text(R.string.source_opds_readd_https));
        }
        source = migrateLegacyPassword(source);
        synchronized (this) {
            if (migrationNotPersisted && !source.encryptedPassword.isEmpty()) write(read());
        }
        return source.encryptedPassword.isEmpty() ? "" : passwordProtection.open(id, source.encryptedPassword);
    }

    // Called on a background thread. A failed record never prevents the others from migrating.
    void migrateLegacyPasswords() {
        for (Source source : all()) {
            try {
                migrateLegacyPassword(source);
            } catch (IOException unavailable) {
                // The original remains available for a later retry, but is never sent by OPDS.
            }
        }
    }

    private Source migrateLegacyPassword(Source snapshot) throws IOException {
        if (snapshot.legacyPassword.isEmpty()) return snapshot;
        String protectedPassword = passwordProtection.seal(snapshot.id, snapshot.legacyPassword);
        if (protectedPassword.isEmpty()) throw new IOException(UiLanguage.text(R.string.source_opds_seal_failed));
        synchronized (this) {
            Map<String, Source> sources = read();
            Source current = sources.get(snapshot.id);
            if (current == null) throw new IOException(UiLanguage.text(R.string.source_disconnected));
            if (!current.legacyPassword.equals(snapshot.legacyPassword)
                    || !current.username.equals(snapshot.username) || !current.url.equals(snapshot.url)) {
                if (current.legacyPassword.isEmpty() && current.username.equals(snapshot.username)
                        && current.url.equals(snapshot.url)) return current;
                throw new IOException(UiLanguage.text(R.string.source_changed));
            }
            Source migrated = current.withEncryptedPassword(protectedPassword);
            sources.put(snapshot.id, migrated);
            migrationNotPersisted = true;
            write(sources);
            return migrated;
        }
    }

    synchronized void disconnect(String id) throws IOException {
        Map<String, Source> sources = read();
        sources.remove(id);
        write(sources);
    }

    private Map<String, Source> read() {
        Map<String, Source> result = new LinkedHashMap<>();
        try {
            JSONArray data = new JSONArray(preferences.getString("sources", "[]"));
            for (int i = 0; i < data.length(); i++) {
                Source source = Source.fromJson(data.getJSONObject(i));
                result.put(source.id, source);
            }
        } catch (JSONException malformed) {
            throw new IllegalStateException(UiLanguage.text(R.string.source_read_failed), malformed);
        }
        return result;
    }

    private void write(Map<String, Source> sources) throws IOException {
        JSONArray data = new JSONArray();
        try {
            for (Source source : sources.values()) data.put(source.toJson());
        } catch (JSONException error) {
            throw new IOException(UiLanguage.text(R.string.source_write_failed), error);
        }
        if (!preferences.edit().putString("sources", data.toString()).commit()) {
            throw new IOException(UiLanguage.text(R.string.source_save_failed));
        }
        migrationNotPersisted = false;
    }

    private static String key(String kind, String value) {
        return kind + "-" + UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String value(String name) {
        return name == null ? "" : name;
    }

    private static String title(String group, String fallback) {
        switch (group) {
            case "01_flibusta_full": return "Флибуста · все форматы";
            case "02_librusec_full": return "Либрусек";
            case "03_traum": return "Traum";
            case "04_fidonet": return "Fidonet";
            case "05_flibusta_fb2_only": return "Флибуста · FB2";
            case "06_audiobooks": return "Фантастика: избранное · аудио";
            case "": return fallback == null || fallback.isEmpty() ? "Раздача" : fallback;
            default: return group.replace('_', ' ');
        }
    }
}
