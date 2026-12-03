package ru.knigotor.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

public final class TorrentCollectionImport {
    public static final long MAX_COLLECTION_BYTES = 128L * 1024 * 1024;
    private static final long MAX_EXPANDED_BYTES = 256L * 1024 * 1024;
    private static final int MAX_MAGNET_LIST_BYTES = 2 * 1024 * 1024;
    private static final int MAX_NESTED_DEPTH = 4;
    private static final int MAX_ZIP_ENTRIES = 25_000;
    private static final String INDIVIDUAL_GROUP_PREFIX = "source:";
    private static final Pattern MAGNET = Pattern.compile("magnet:\\?[^\\s\\p{Z}<>]+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TRACK_NUMBER = Pattern.compile(
            "^(?:(?:track|part|chapter|трек|часть|глава)\\s*[-_. ]*)?([0-9]{1,3})"
                    + "(?:$|\\s*[-_.]\\s*.+$)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private TorrentCollectionImport() {
    }

    public static final class Source {
        public final String group;
        public final String path;
        public final String title;
        /** The torrent's information hash, or a content hash for unparsed metainfo. */
        public final String key;
        /** The hash of the original metainfo bytes or original magnet URI. */
        public final String reference;
        public final File file;
        public final TorrentMeta meta;
        public final String magnet;
        public final File localIndex;
        public final String issue;

        private Source(String group, String path, String title, String key, String reference,
                       File file, TorrentMeta meta, String magnet, File localIndex, String issue) {
            this.group = group;
            this.path = path;
            this.title = title;
            this.key = key;
            this.reference = reference;
            this.file = file;
            this.meta = meta;
            this.magnet = magnet;
            this.localIndex = localIndex;
            this.issue = issue;
        }

        private Source withGroup(String assigned) {
            if (assigned.equals(group)) return this;
            return new Source(assigned, path, title, key, reference, file, meta, magnet, localIndex, issue);
        }
    }

    public interface Progress {
        void discovered(int count);
    }

    public static final class DirectBook {
        public final Inpx.Book book;
        public final List<TorrentMeta.Entry> parts;
        public final boolean audio;

        private DirectBook(Inpx.Book book, List<TorrentMeta.Entry> parts, boolean audio) {
            this.book = book;
            this.parts = Collections.unmodifiableList(parts);
            this.audio = audio;
        }
    }

    public static List<Source> discover(File input, File metainfoDir) throws IOException {
        return discover(input, input.getName(), metainfoDir);
    }

    public static List<Source> discover(File input, String displayName, File metainfoDir)
            throws IOException {
        return discover(input, displayName, metainfoDir, null);
    }

    public static List<Source> discover(File input, String displayName, File metainfoDir,
                                        Progress progress) throws IOException {
        if (!input.isFile() || input.length() == 0 || input.length() > MAX_COLLECTION_BYTES) {
            throw new IOException("Файл источников пуст или превышает 128 МиБ.");
        }
        checkInterrupted();
        String path = displayName == null || displayName.isEmpty() ? input.getName() : displayName;
        String format = extension(path);
        Discovery found = new Discovery(metainfoDir, progress);
        try (BufferedInputStream stream = new BufferedInputStream(new FileInputStream(input))) {
            stream.mark(2);
            int first = stream.read();
            int second = stream.read();
            stream.reset();
            if (format.equals("inpx")) {
                found.readIndex(stream, "", path);
            } else if ((first == 'P' && second == 'K') || format.equals("zip")) {
                found.readZip(input, "", "", 0);
            } else if ((first == 'd' && second >= '0' && second <= '9') || format.equals("torrent")) {
                found.add(torrent(readLimited(stream, TorrentMeta.MAX_META_BYTES), "", path, metainfoDir));
            } else {
                found.readMagnetList(stream, "", path);
            }
        }
        return requireSources(assignGroups(found.sources));
    }

    private static List<Source> requireSources(List<Source> sources) throws IOException {
        if (sources.isEmpty()) {
            throw new IOException("Не найдено .torrent, INPX или magnet-ссылок.");
        }
        return Collections.unmodifiableList(sources);
    }

    private static final class Discovery {
        final File destination;
        final Progress progress;
        final List<Source> sources = new ArrayList<>();
        long expandedBytes;
        int entriesVisited;

        Discovery(File destination, Progress progress) {
            this.destination = destination;
            this.progress = progress;
        }

        void add(Source source) {
            sources.add(source);
            if (progress != null) progress.discovered(sources.size());
        }

        void readZip(File input, String pathPrefix, String groupPrefix, int depth) throws IOException {
            try (ZipFile zip = new ZipFile(input)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    checkInterrupted();
                    if (++entriesVisited > MAX_ZIP_ENTRIES) {
                        throw new IOException("В комплекте ZIP слишком много записей.");
                    }
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String relative = entry.getName();
                    String format = extension(relative);
                    long limit = fileLimit(format);
                    if (limit == 0 || (isMagnetList(format) && entry.getSize() > limit)) continue;
                    if (entry.getSize() > limit || entry.getSize() > MAX_EXPANDED_BYTES - expandedBytes) {
                        throw new IOException("Файл метаданных в ZIP превышает допустимый размер.");
                    }
                    String path = pathPrefix + relative;
                    String group = joinPath(groupPrefix, folder(relative.replace('\\', '/')));
                    try (InputStream stream = zip.getInputStream(entry)) {
                        switch (format) {
                            case "zip":
                                readNestedZip(stream, path, group, depth);
                                break;
                            case "torrent":
                                byte[] bytes = readLimited(stream, remainingLimit(TorrentMeta.MAX_META_BYTES));
                                expandedBytes += bytes.length;
                                add(torrent(bytes, group, path, destination));
                                break;
                            case "inpx":
                                readIndex(stream, group, path);
                                break;
                            default:
                                readMagnetList(stream, group, path);
                                break;
                        }
                    }
                }
            }
        }

        void readNestedZip(InputStream input, String path, String group, int depth) throws IOException {
            if (depth >= MAX_NESTED_DEPTH) {
                throw new IOException("В комплекте ZIP слишком много уровней вложенности.");
            }
            Files.createDirectories(destination.toPath());
            File staging = File.createTempFile("nested-", ".zip", destination);
            try {
                String reference = copy(input, staging);
                try {
                    readZip(staging, path + "!/", joinPath(group, withoutExtension(baseName(path))), depth + 1);
                } catch (ZipException invalid) {
                    add(new Source(group, path, baseName(path), reference, reference, null,
                            null, null, null, "Не удалось прочитать вложенный ZIP."));
                }
            } finally {
                staging.delete();
            }
        }

        void readIndex(InputStream input, String group, String path) throws IOException {
            Files.createDirectories(destination.toPath());
            File staging = File.createTempFile("index-", ".tmp", destination);
            try {
                String reference = copy(input, staging);
                String title = withoutExtension(baseName(path));
                try (InputStream prefix = new FileInputStream(staging)) {
                    if (prefix.read() != 'P' || prefix.read() != 'K') {
                        add(new Source(group, path, title, reference, reference, null, null,
                                null, null, "Локальный INPX повреждён."));
                        return;
                    }
                }
                File saved = new File(destination, reference + ".inpx");
                moveNewFile(staging, saved);
                add(new Source(group, path, title, reference, reference, null, null, null, saved, null));
            } finally {
                staging.delete();
            }
        }

        void readMagnetList(InputStream input, String group, String path) throws IOException {
            byte[] data = readLimited(input, remainingLimit(MAX_MAGNET_LIST_BYTES));
            expandedBytes += data.length;
            String text = decodeText(data);
            if (extension(path).equals("webloc")) {
                text = text.replace("&quot;", "\"").replace("&apos;", "'")
                        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
            }
            for (Source source : parseMagnetList(text, group, path)) add(source);
        }

        private String copy(InputStream input, File destination) throws IOException {
            MessageDigest digest = sha256Digest();
            int limit = remainingLimit((int) MAX_COLLECTION_BYTES);
            int copied = 0;
            try (FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) >= 0; ) {
                    checkInterrupted();
                    if (count > limit - copied) {
                        throw new IOException("Файл метаданных превышает допустимый размер.");
                    }
                    output.write(buffer, 0, count);
                    digest.update(buffer, 0, count);
                    copied += count;
                }
            }
            expandedBytes += copied;
            return hex(digest.digest());
        }

        private int remainingLimit(int limit) {
            return (int) Math.min(limit, MAX_EXPANDED_BYTES - expandedBytes);
        }
    }

    private static long fileLimit(String extension) {
        if (extension.equals("torrent")) return TorrentMeta.MAX_META_BYTES;
        if (extension.equals("zip") || extension.equals("inpx")) return MAX_COLLECTION_BYTES;
        return isMagnetList(extension) ? MAX_MAGNET_LIST_BYTES : 0;
    }

    private static boolean isMagnetList(String extension) {
        switch (extension) {
            case "txt": case "magnet": case "md": case "url": case "webloc":
                return true;
            default:
                return false;
        }
    }

    private static String decodeText(byte[] data) {
        if (data.length >= 2) {
            if (data[0] == (byte) 0xff && data[1] == (byte) 0xfe) {
                return new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
            }
            if (data[0] == (byte) 0xfe && data[1] == (byte) 0xff) {
                return new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE);
            }
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    public static boolean isIndividualGroup(String group) {
        return group != null && group.startsWith(INDIVIDUAL_GROUP_PREFIX);
    }

    private static List<Source> assignGroups(List<Source> sources) {
        Set<String> explicitMagnets = new HashSet<>();
        List<Source> payloads = new ArrayList<>();
        for (Source source : sources) {
            if (source.magnet != null && !isMarkdownMagnet(source)) {
                explicitMagnets.add(source.reference);
            }
        }

        Map<String, Set<String>> explicitGroupsByKey = new LinkedHashMap<>();
        for (Source source : sources) {
            if (isDuplicateMarkdownMagnet(source, explicitMagnets)) continue;
            if ((source.meta != null || source.magnet != null) && !isIndex(source)) {
                payloads.add(source);
                if (!source.group.isEmpty()) {
                    explicitGroupsByKey.computeIfAbsent(source.key, ignored -> new HashSet<>())
                            .add(source.group);
                }
            }
        }

        Map<Source, String> payloadGroups = new LinkedHashMap<>();
        for (Source source : payloads) {
            String group = source.group;
            if (group.isEmpty()) {
                Set<String> alternatives = explicitGroupsByKey.get(source.key);
                group = alternatives != null && alternatives.size() == 1
                        ? alternatives.iterator().next() : individualGroup(source.key);
            }
            payloadGroups.put(source, group);
        }

        List<Source> assigned = new ArrayList<>();
        Set<String> seenMagnets = new HashSet<>();
        for (Source source : sources) {
            if (isDuplicateMarkdownMagnet(source, explicitMagnets)) continue;
            String group = payloadGroups.get(source);
            if (group == null && isIndex(source)) {
                group = matchIndex(source, payloadGroups);
            }
            if (group == null) {
                group = source.group.isEmpty() ? individualGroup(source.key) : source.group;
            }
            if (source.magnet == null || seenMagnets.add(group + "\u0000" + source.reference)) {
                assigned.add(source.withGroup(group));
            }
        }
        return assigned;
    }

    private static boolean isIndex(Source source) {
        if (source.localIndex != null) return true;
        if (source.meta == null || source.meta.index == null) return false;
        for (TorrentMeta.Entry entry : source.meta.entries) {
            if (!entry.pad && entry.size > 0 && !extension(entry.path).equals("inpx")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDuplicateMarkdownMagnet(Source source, Set<String> explicitMagnets) {
        return source.magnet != null && explicitMagnets.contains(source.reference) && isMarkdownMagnet(source);
    }

    private static boolean isMarkdownMagnet(Source source) {
        int anchor = source.path.lastIndexOf('#');
        return anchor >= 0 && extension(source.path.substring(0, anchor)).equals("md");
    }

    private static String matchIndex(Source index, Map<Source, String> payloadGroups) {
        Set<String> sameName = new HashSet<>();
        Set<String> nearby = new HashSet<>();
        Set<String> indexNames = nameFamilies(index);
        for (Map.Entry<Source, String> item : payloadGroups.entrySet()) {
            Source payload = item.getKey();
            if (!index.group.isEmpty() && index.group.equals(payload.group)) {
                return item.getValue();
            }
            if (!Collections.disjoint(indexNames, nameFamilies(payload))) {
                sameName.add(item.getValue());
            }
            if (index.group.isEmpty() || (!payload.group.isEmpty()
                    && (index.group.startsWith(payload.group + "/")
                    || payload.group.startsWith(index.group + "/")))) {
                nearby.add(item.getValue());
            }
        }
        if (sameName.size() == 1) return sameName.iterator().next();
        if (!sameName.isEmpty()) nearby.retainAll(sameName);
        return nearby.size() == 1 ? nearby.iterator().next() : null;
    }

    private static Set<String> nameFamilies(Source source) {
        Set<String> names = new HashSet<>();
        names.add(nameFamily(source.title));
        if (source.magnet == null) {
            names.add(nameFamily(withoutExtension(baseName(source.path))));
        }
        if (source.meta != null && source.meta.index != null) {
            names.add(nameFamily(withoutExtension(source.meta.index.name())));
        }
        names.remove("");
        return names;
    }

    private static String nameFamily(String title) {
        String[] words = title.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+");
        int length = words.length;
        while (length > 0 && isSourceSuffix(words[length - 1])) length--;
        StringBuilder family = new StringBuilder();
        for (int index = 0; index < length; index++) {
            if (words[index].isEmpty()) continue;
            if (family.length() > 0) family.append(' ');
            family.append(words[index]);
        }
        return family.toString();
    }

    private static boolean isSourceSuffix(String word) {
        switch (word) {
            case "": case "torrent": case "inpx": case "index": case "metadata":
            case "all": case "local": case "full": case "fb2": case "usr": case "mhl":
            case "payload": case "books": case "catalog":
                return true;
            default:
                return word.matches("[0-9]{1,4}");
        }
    }

    private static String individualGroup(String key) {
        return INDIVIDUAL_GROUP_PREFIX + key;
    }

    private static Source torrent(byte[] bytes, String group, String path, File destination)
            throws IOException {
        TorrentMeta meta = null;
        String issue = null;
        try {
            meta = TorrentMeta.parse(bytes);
        } catch (IOException invalid) {
            issue = invalid.getMessage();
        }
        String reference = sha256(bytes);
        Files.createDirectories(destination.toPath());
        File saved = new File(destination, reference + ".torrent");
        if (!saved.isFile() || saved.length() != bytes.length) {
            File staging = File.createTempFile("torrent-", ".tmp", destination);
            try {
                Files.write(staging.toPath(), bytes);
                moveNewFile(staging, saved);
            } finally {
                staging.delete();
            }
        }
        return new Source(group, path, meta == null ? baseName(path) : meta.name,
                meta == null ? reference : meta.key, reference, saved, meta, null, null, issue);
    }

    private static void moveNewFile(File staging, File saved) throws IOException {
        checkInterrupted();
        Files.move(staging.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    public static List<Source> parseMagnets(String text, String group, String sourcePath) {
        return Collections.unmodifiableList(assignGroups(parseMagnetList(text, group, sourcePath)));
    }

    private static List<Source> parseMagnetList(String text, String group, String sourcePath) {
        List<Source> result = new ArrayList<>();
        String[] lines = text.split("\\r\\n|\\r|\\n", -1);
        boolean markdown = extension(sourcePath).equals("md");
        for (int line = 0; line < lines.length; line++) {
            Matcher matches = MAGNET.matcher(lines[line]);
            int onLine = 0;
            while (matches.find()) {
                onLine++;
                String uri = matches.group();
                if (markdown) {
                    if (matches.start() >= 2 && lines[line].substring(matches.start() - 2, matches.start()).equals("](")
                            && uri.endsWith(")")) {
                        uri = uri.substring(0, uri.length() - 1);
                    }
                    if (matches.start() > 0 && lines[line].charAt(matches.start() - 1) == '`' && uri.endsWith("`")) {
                        uri = uri.substring(0, uri.length() - 1);
                    }
                }
                String key = null;
                String title = null;
                for (String parameter : uri.substring("magnet:?".length()).split("&")) {
                    int equals = parameter.indexOf('=');
                    if (equals < 0) continue;
                    String value = decodeParameter(parameter.substring(equals + 1));
                    if (value == null) continue;
                    String name = parameter.substring(0, equals);
                    if (name.equalsIgnoreCase("xt")) {
                        String candidate = magnetKey(value);
                        if (candidate != null && (key == null || key.startsWith("v2-"))) {
                            key = candidate;
                        }
                    } else if (name.equalsIgnoreCase("dn") && title == null && !value.trim().isEmpty()) {
                        title = value.trim();
                    }
                }
                if (key != null) {
                    String reference = sha256(uri.getBytes(StandardCharsets.UTF_8));
                    String path = sourcePath + "#" + (line + 1)
                            + (onLine > 1 ? "." + onLine : "");
                    result.add(new Source(group, path, title == null ? "Magnet " + key.substring(0, 8) : title,
                            key, reference, null, null, uri, null, null));
                }
            }
        }
        return result;
    }

    private static String decodeParameter(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8.name());
        } catch (IllegalArgumentException invalidPercentEncoding) {
            return null;
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String magnetKey(String exactTopic) {
        String value = exactTopic.toLowerCase(Locale.ROOT);
        if (value.startsWith("urn:btih:")) {
            String hash = value.substring("urn:btih:".length());
            if (isHex(hash, 40)) return hash;
            return hash.length() == 32 ? fromBase32(hash) : null;
        }
        if (value.startsWith("urn:btmh:1220")) {
            String hash = value.substring("urn:btmh:1220".length());
            if (isHex(hash, 64)) return "v2-" + hash;
        }
        return null;
    }

    private static boolean isHex(String value, int length) {
        if (value.length() != length) return false;
        for (int index = 0; index < length; index++) {
            char ch = value.charAt(index);
            if ((ch < '0' || ch > '9') && (ch < 'a' || ch > 'f')) return false;
        }
        return true;
    }

    private static String fromBase32(String value) {
        byte[] hash = new byte[20];
        int filled = 0;
        int bits = 0;
        int pending = 0;
        for (int index = 0; index < value.length(); index++) {
            int digit = BASE32.indexOf(Character.toUpperCase(value.charAt(index)));
            if (digit < 0) return null;
            pending = (pending << 5) | digit;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                hash[filled++] = (byte) (pending >> bits);
                pending &= (1 << bits) - 1;
            }
        }
        return hex(hash);
    }

    private static String sha256(byte[] bytes) {
        return hex(sha256Digest().digest(bytes));
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder output = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) {
            output.append(Character.forDigit((item >>> 4) & 15, 16));
            output.append(Character.forDigit(item & 15, 16));
        }
        return output.toString();
    }

    private static byte[] readLimited(InputStream stream, int maximum) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[32 * 1024];
        for (int count; (count = stream.read(buffer)) >= 0; ) {
            checkInterrupted();
            if (count > maximum - bytes.size()) {
                throw new IOException("Файл метаданных превышает допустимый размер.");
            }
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    public static List<DirectBook> directEntries(TorrentMeta meta) {
        return directEntries(meta.entries);
    }

    /** Produce the same book records and numbered audio groups for the files of a single ISO. */
    public static List<DirectBook> directImageEntries(List<SparseIso.Entry> image) {
        List<TorrentMeta.Entry> entries = new ArrayList<>(image.size());
        for (SparseIso.Entry file : image) {
            entries.add(new TorrentMeta.Entry(file.path, file.offset, file.size));
        }
        return directEntries(entries);
    }

    private static List<DirectBook> directEntries(List<TorrentMeta.Entry> entries) {
        Map<String, List<TorrentMeta.Entry>> audioFolders = new LinkedHashMap<>();
        for (TorrentMeta.Entry entry : entries) {
            if (!entry.pad && entry.size > 0 && isAudio(entry.path) && !folder(entry.path).isEmpty()) {
                audioFolders.computeIfAbsent(folder(entry.path), ignored -> new ArrayList<>()).add(entry);
            }
        }
        Map<String, List<TorrentMeta.Entry>> albums = new LinkedHashMap<>();
        for (Map.Entry<String, List<TorrentMeta.Entry>> folder : audioFolders.entrySet()) {
            List<TorrentMeta.Entry> tracks = orderedTracks(folder.getValue());
            if (tracks != null) albums.put(folder.getKey(), tracks);
        }

        Set<String> emitted = new HashSet<>();
        List<DirectBook> books = new ArrayList<>();
        for (TorrentMeta.Entry entry : entries) {
            if (entry.pad || entry.size == 0) continue;
            if (isAudio(entry.path)) {
                String folder = folder(entry.path);
                List<TorrentMeta.Entry> tracks = albums.get(folder);
                if (tracks == null) {
                    books.add(directBook(withoutExtension(entry.name()), Collections.singletonList(entry), true));
                } else if (emitted.add(folder)) {
                    books.add(directBook(baseName(folder), tracks, true));
                }
            } else if (isTextBook(entry.name())) {
                books.add(directBook(withoutExtension(entry.name()), Collections.singletonList(entry), false));
            }
        }
        return Collections.unmodifiableList(books);
    }

    private static List<TorrentMeta.Entry> orderedTracks(List<TorrentMeta.Entry> entries) {
        if (entries.size() < 2) return null;
        Map<Integer, TorrentMeta.Entry> byNumber = new LinkedHashMap<>();
        for (TorrentMeta.Entry entry : entries) {
            Matcher matcher = TRACK_NUMBER.matcher(withoutExtension(entry.name()));
            if (!matcher.matches()) return null;
            int number = Integer.parseInt(matcher.group(1));
            if (byNumber.put(number, entry) != null) return null;
        }
        List<Integer> order = new ArrayList<>(byNumber.keySet());
        Collections.sort(order);
        List<TorrentMeta.Entry> tracks = new ArrayList<>(entries.size());
        for (int position : order) tracks.add(byNumber.get(position));
        return tracks;
    }

    private static DirectBook directBook(String label, List<TorrentMeta.Entry> parts, boolean audio) {
        long bytes = 0;
        for (TorrentMeta.Entry part : parts) bytes += part.size;
        String[] names = label.split(" (?:-|–|—) ", 2);
        String author = names.length == 2 ? names[0].trim() : "";
        String title = names.length == 2 ? names[1].trim() : label.trim();
        if (title.isEmpty()) title = parts.get(0).name();
        return new DirectBook(new Inpx.Book(title, author, "", "", "", "", parts.get(0).path, bytes),
                parts, audio);
    }

    public static boolean isAudio(String path) {
        switch (extension(path)) {
            case "mp3": case "m4b": case "m4a": case "aac": case "flac":
            case "ogg": case "opus": case "wav": case "wma":
                return true;
            default:
                return false;
        }
    }

    private static boolean isTextBook(String name) {
        switch (extension(name)) {
            case "txt":
                String stem = withoutExtension(name).toLowerCase(Locale.ROOT);
                return !stem.equals("readme") && !stem.startsWith("readme_") && !stem.equals("read me")
                        && !stem.equals("tree") && !stem.equals("newfiles") && !stem.endsWith(".bbs")
                        && !stem.equals("license") && !stem.equals("version") && !stem.startsWith("!прочти");
            case "fb2": case "epub": case "pdf": case "djvu": case "djv": case "mobi":
            case "azw": case "azw3": case "rtf": case "doc": case "docx": case "odt":
                return true;
            default:
                return false;
        }
    }

    private static String extension(String path) {
        String name = baseName(path);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String withoutExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 ? name : name.substring(0, dot);
    }

    private static String baseName(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    }

    private static String folder(String path) {
        int separator = path.lastIndexOf('/');
        return separator < 0 ? "" : path.substring(0, separator);
    }

    private static String joinPath(String parent, String path) {
        if (parent.isEmpty()) return path;
        return path.isEmpty() ? parent : parent + "/" + path;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Импорт источников отменён.");
        }
    }
}
