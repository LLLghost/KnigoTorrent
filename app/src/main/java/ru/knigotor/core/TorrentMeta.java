package ru.knigotor.core;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class TorrentMeta {
    public static final int MAX_META_BYTES = 10_000_000;
    public static final int MAX_PIECE_BYTES = 32 * 1024 * 1024;

    public static final class Entry {
        public final String path;
        public final long offset;
        public final long size;
        public final boolean pad;

        Entry(String path, long offset, long size) {
            this(path, offset, size, false);
        }

        Entry(String path, long offset, long size, boolean pad) {
            this.path = path;
            this.offset = offset;
            this.size = size;
            this.pad = pad;
        }

        public String name() {
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    public final String name;
    public final String key;
    public final long totalBytes;
    public final int pieceSize;
    public final List<Entry> entries;
    public final Entry index;

    private final Map<String, Entry> paths = new LinkedHashMap<>();
    private final Map<String, Entry> basenames = new LinkedHashMap<>();

    private TorrentMeta(String name, String key, long totalBytes, int pieceSize, List<Entry> entries) {
        this.name = name;
        this.key = key;
        this.totalBytes = totalBytes;
        this.pieceSize = pieceSize;
        this.entries = Collections.unmodifiableList(entries);

        Entry preferred = null;
        for (Entry entry : entries) {
            if (entry.pad) continue;
            String path = normalize(entry.path);
            if (paths.containsKey(path)) {
                paths.put(path, null);
            } else {
                paths.put(path, entry);
            }
            String basename = normalize(entry.name());
            if (basenames.containsKey(basename)) {
                basenames.put(basename, null);
            } else {
                basenames.put(basename, entry);
            }
            if (path.endsWith(".inpx")
                    && (preferred == null || path.endsWith("_local.inpx"))) {
                preferred = entry;
            }
        }
        this.index = preferred;
    }

    public Entry archive(String name) {
        String path = normalize(name);
        Entry fullMatch = paths.get(path);
        if (fullMatch != null) return fullMatch;
        return basenames.get(path.substring(path.lastIndexOf('/') + 1));
    }

    private static String normalize(String path) {
        return path.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    public static TorrentMeta load(File file) throws IOException {
        if (file.length() <= 0 || file.length() > MAX_META_BYTES) {
            throw new IOException("Размер файла .torrent превышает лимит или файл пуст.");
        }
        return parse(Files.readAllBytes(file.toPath()));
    }

    public static TorrentMeta parse(byte[] bytes) throws IOException {
        Parser parser = new Parser(bytes);
        if (bytes.length == 0 || bytes.length > MAX_META_BYTES || !parser.take('d')) {
            throw invalid();
        }
        Map<?, ?> info = null;
        int infoStart = 0;
        int infoEnd = 0;
        while (!parser.take('e')) {
            byte[] field = parser.string();
            int start = parser.position;
            Object value = parser.value(1);
            if (Arrays.equals(field, new byte[]{'i', 'n', 'f', 'o'})) {
                if (info != null || !(value instanceof Map)) throw invalid();
                info = (Map<?, ?>) value;
                infoStart = start;
                infoEnd = parser.position;
            }
        }
        if (parser.position != bytes.length || info == null) throw invalid();

        long pieceSize = number(info.get("piece length"));
        Object hashes = info.get("pieces");
        if (!(hashes instanceof byte[])) {
            throw new IOException("Нужен .torrent BitTorrent v1 или гибрид v1/v2.");
        }
        if (pieceSize < 1 || pieceSize > MAX_PIECE_BYTES) {
            throw new IOException("В этой версии размер торрент-блока ограничен 32 МиБ.");
        }

        String name = decoded(info.containsKey("name.utf-8") ? info.get("name.utf-8") : info.get("name"));
        validateComponent(name);
        List<Entry> entries = new ArrayList<>();
        long total = 0;
        Object fileList = info.get("files");
        if (fileList instanceof List) {
            for (Object item : (List<?>) fileList) {
                if (!(item instanceof Map)) throw invalid();
                Map<?, ?> entry = (Map<?, ?>) item;
                Object pathValue = entry.containsKey("path.utf-8") ? entry.get("path.utf-8") : entry.get("path");
                if (!(pathValue instanceof List) || ((List<?>) pathValue).isEmpty()) throw invalid();
                StringBuilder path = new StringBuilder();
                for (Object itemName : (List<?>) pathValue) {
                    String component = decoded(itemName);
                    validateComponent(component);
                    if (path.length() > 0) path.append('/');
                    path.append(component);
                }
                long length = number(entry.get("length"));
                if (length < 0 || total > Long.MAX_VALUE - length) throw invalid();
                entries.add(new Entry(path.toString(), total, length, isPadding(entry.get("attr"))));
                total += length;
            }
        } else {
            total = number(info.get("length"));
            entries.add(new Entry(name, 0, total));
        }
        byte[] hashesBytes = (byte[]) hashes;
        if (total <= 0 || hashesBytes.length % 20 != 0
                || hashesBytes.length / 20 != (total - 1) / pieceSize + 1) throw invalid();

        String key;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(bytes, infoStart, infoEnd - infoStart);
            StringBuilder hex = new StringBuilder(40);
            for (byte item : digest.digest()) {
                hex.append(Character.forDigit((item >>> 4) & 15, 16));
                hex.append(Character.forDigit(item & 15, 16));
            }
            key = hex.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
        return new TorrentMeta(name, key, total, (int) pieceSize, entries);
    }

    private static void validateComponent(String value) throws IOException {
        if (value.isEmpty() || value.equals(".") || value.equals("..")
                || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || value.indexOf('\0') >= 0) throw invalid();
    }

    private static boolean isPadding(Object attributes) {
        if (attributes instanceof byte[]) {
            for (byte attribute : (byte[]) attributes) {
                if (attribute == 'p') return true;
            }
        }
        return false;
    }

    private static long number(Object value) throws IOException {
        if (!(value instanceof Long)) throw invalid();
        return (Long) value;
    }

    private static String decoded(Object value) throws IOException {
        if (!(value instanceof byte[])) throw invalid();
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap((byte[]) value)).toString();
        } catch (CharacterCodingException error) {
            throw new IOException("Внутренние имена .torrent должны быть в UTF-8.", error);
        }
    }

    private static IOException invalid() {
        return new IOException("Повреждённый или неподдерживаемый файл .torrent.");
    }

    private static final class Parser {
        final byte[] data;
        int position;
        int values;

        Parser(byte[] data) {
            this.data = data;
        }

        boolean take(char marker) {
            if (position == data.length || data[position] != marker) return false;
            position++;
            return true;
        }

        byte[] string() throws IOException {
            int start = position;
            int length = 0;
            while (position < data.length && data[position] >= '0' && data[position] <= '9') {
                length = length * 10 + (data[position++] - '0');
                if (length > data.length) throw invalid();
            }
            if (position == start || !take(':') || length > data.length - position) throw invalid();
            byte[] string = Arrays.copyOfRange(data, position, position + length);
            position += length;
            return string;
        }

        Object value(int depth) throws IOException {
            if (depth > 32 || ++values > 500_000 || position == data.length) throw invalid();
            if (take('i')) {
                int start = position;
                while (position < data.length && data[position] != 'e') {
                    if (position - start > 20) throw invalid();
                    position++;
                }
                int length = position - start;
                if (!take('e')) throw invalid();
                try {
                    return Long.parseLong(new String(data, start, length, StandardCharsets.US_ASCII));
                } catch (NumberFormatException error) {
                    throw invalid();
                }
            }
            if (take('l')) {
                List<Object> result = new ArrayList<>();
                while (!take('e')) result.add(value(depth + 1));
                return result;
            }
            if (take('d')) {
                Map<String, Object> result = new LinkedHashMap<>();
                while (!take('e')) {
                    String key = new String(string(), StandardCharsets.ISO_8859_1);
                    if (result.containsKey(key)) throw invalid();
                    result.put(key, value(depth + 1));
                }
                return result;
            }
            return string();
        }
    }
}
