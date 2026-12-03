package ru.knigotor.core;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

public final class Inpx {
    private static final String DEFAULT_STRUCTURE =
            "AUTHOR;GENRE;TITLE;SERIES;SERNO;FILE;SIZE;LIBID;DEL;EXT;DATE;LANG;KEYWORDS;FOLDER";
    private static final int MAX_LINE_LENGTH = 256 * 1024;
    private static final Pattern DECIMAL_NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:[.,][0-9]*)?|[.,][0-9]+)");

    private Inpx() {
    }

    public interface BookConsumer {
        void accept(Book book) throws IOException;
    }

    public static final class Book {
        public final String title;
        public final String author;
        public final String series;
        public final String genre;
        public final String language;
        public final String archive;
        public final String file;
        public final long size;
        public final String seriesNumber;
        public final BigDecimal seriesPosition;
        public final String rawAuthors;
        public final List<String> authors;

        public Book(String title, String author, String series, String genre, String language,
                    String archive, String file, long size) {
            this(title, author, series, genre, language, archive, file, size, "", null);
        }

        public Book(String title, String author, String series, String genre, String language,
                    String archive, String file, long size, String seriesNumber, String rawAuthors) {
            this(title, author, series, genre, language, archive, file, size, seriesNumber, rawAuthors,
                    rawAuthors == null ? authorsFromLabel(author) : authorNames(rawAuthors));
        }

        private Book(String title, String author, String series, String genre, String language,
                     String archive, String file, long size, String seriesNumber, String rawAuthors,
                     List<String> authors) {
            this.title = title;
            this.author = author;
            this.series = series;
            this.genre = genre;
            this.language = language;
            this.archive = archive;
            this.file = file;
            this.size = size;
            String number = seriesNumber == null ? "" : seriesNumber.trim();
            BigDecimal position = parsePosition(number);
            boolean unknown = position != null && position.signum() == 0;
            this.seriesNumber = unknown ? "" : number;
            this.seriesPosition = unknown ? null : position;
            this.rawAuthors = rawAuthors;
            this.authors = Collections.unmodifiableList(authors);
        }

        public boolean sameBook(Book other) {
            return other != null && archive.equals(other.archive) && file.equals(other.file);
        }
    }

    private static BigDecimal parsePosition(String value) {
        if (value.isEmpty() || value.length() > 48 || !DECIMAL_NUMBER.matcher(value).matches()) {
            return null;
        }
        return new BigDecimal(value.replace(',', '.'));
    }

    public static long parse(File inpx, BookConsumer sink) throws IOException {
        ZipFile opened;
        try {
            opened = new ZipFile(inpx);
        } catch (ZipException badDirectory) {
            // Some INPX exports have readable local entries but no ZIP end record.
            return parseLocalEntries(inpx, sink);
        }
        try (ZipFile zip = opened) {
            Map<String, Integer> columns = readColumns(zip);
            long count = 0;
            boolean hasRecords = false;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!isRecordEntry(entry)) {
                    continue;
                }
                hasRecords = true;
                try (InputStream input = zip.getInputStream(entry)) {
                    count += readRecords(archiveForRecord(entry.getName()), input, columns, sink);
                }
            }
            return requireRecords(hasRecords, count);
        }
    }

    private static long parseLocalEntries(File inpx, BookConsumer sink) throws IOException {
        Map<String, Integer> columns = columnsFor(DEFAULT_STRUCTURE);
        try (ZipInputStream zip = openLocalEntries(inpx)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                checkInterrupted();
                if ("structure.info".equalsIgnoreCase(entry.getName())) {
                    columns = readColumns(zip);
                    break;
                }
            }
        }
        long count = 0;
        boolean hasRecords = false;
        try (ZipInputStream zip = openLocalEntries(inpx)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                checkInterrupted();
                if (isRecordEntry(entry)) {
                    hasRecords = true;
                    count += readRecords(archiveForRecord(entry.getName()), zip, columns, sink);
                }
            }
        }
        return requireRecords(hasRecords, count);
    }

    private static Map<String, Integer> readColumns(ZipFile zip) throws IOException {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if ("structure.info".equalsIgnoreCase(entry.getName())) {
                try (InputStream input = zip.getInputStream(entry)) {
                    return readColumns(input);
                }
            }
        }
        return columnsFor(DEFAULT_STRUCTURE);
    }

    private static Map<String, Integer> readColumns(InputStream input) throws IOException {
        String layout = new LineReader(input).readLine();
        return columnsFor(layout == null || layout.trim().isEmpty() ? DEFAULT_STRUCTURE : layout);
    }

    private static Map<String, Integer> columnsFor(String layout) throws IOException {
        Map<String, Integer> columns = new HashMap<>();
        String[] fields = layout.split(";", -1);
        for (int index = 0; index < fields.length; index++) {
            columns.put(fields[index].trim().toUpperCase(Locale.ROOT), index);
        }
        if (!columns.containsKey("TITLE") || !columns.containsKey("FILE")) {
            throw new IOException("В structure.info отсутствует поле TITLE или FILE.");
        }
        return columns;
    }

    private static ZipInputStream openLocalEntries(File inpx) throws IOException {
        return new ZipInputStream(new BufferedInputStream(new FileInputStream(inpx)));
    }

    private static boolean isRecordEntry(ZipEntry entry) {
        return !entry.isDirectory() && endsWith(entry.getName(), ".inp");
    }

    private static long requireRecords(boolean hasRecords, long count) throws IOException {
        if (!hasRecords) {
            throw new IOException("В каталоге INPX отсутствуют записи .inp.");
        }
        return count;
    }

    private static long readRecords(String defaultArchive, InputStream input,
                                    Map<String, Integer> columns, BookConsumer sink) throws IOException {
        LineReader reader = new LineReader(input);
        long count = 0;
        for (String line; (line = reader.readLine()) != null; ) {
            checkInterrupted();
            Book book = parseBook(line, columns, defaultArchive);
            if (book != null) {
                sink.accept(book);
                count++;
            }
        }
        return count;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Импорт каталога прерван.");
        }
    }

    private static Book parseBook(String line, Map<String, Integer> columns, String defaultArchive) {
        if (line.isEmpty()) {
            return null;
        }
        String[] fields = line.split("\u0004", -1);
        String title = field(fields, columns, "TITLE");
        String name = normalizePath(field(fields, columns, "FILE"));
        if (title.isEmpty() || name.isEmpty() || "1".equals(field(fields, columns, "DEL"))) {
            return null;
        }
        String extension = field(fields, columns, "EXT");
        if (extension.startsWith(".")) {
            extension = extension.substring(1);
        }
        if (!extension.isEmpty() && !endsWith(name, "." + extension)) {
            name += "." + extension;
        } else if (extension.isEmpty() && basename(name).indexOf('.') < 0) {
            name += ".fb2";
        }
        String archive = defaultArchive;
        String folder = normalizePath(field(fields, columns, "FOLDER"));
        if (endsWith(folder, ".zip") || endsWith(folder, ".rar")) {
            archive = folder;
        } else if (!folder.isEmpty()) {
            archive = folder + (folder.endsWith("/") ? "" : "/") + basename(defaultArchive);
        }
        String rawAuthors = field(fields, columns, "AUTHOR");
        List<String> authors = authorNames(rawAuthors);
        return new Book(title, String.join(", ", authors),
                field(fields, columns, "SERIES"), field(fields, columns, "GENRE"),
                field(fields, columns, "LANG"), archive, name,
                sizeOrUnknown(field(fields, columns, "SIZE")),
                field(fields, columns, "SERNO"), rawAuthors, authors);
    }

    private static String field(String[] fields, Map<String, Integer> columns, String name) {
        Integer index = columns.get(name);
        return index == null || index >= fields.length ? "" : fields[index].trim();
    }

    private static long sizeOrUnknown(String size) {
        if (size.isEmpty()) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(size));
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    private static List<String> authorNames(String value) {
        if (value.isEmpty()) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        for (String author : value.split(":")) {
            StringBuilder name = new StringBuilder(author.length());
            for (String part : author.split(",")) {
                String word = part.trim();
                if (!word.isEmpty()) {
                    if (name.length() > 0) name.append(' ');
                    name.append(word);
                }
            }
            if (name.length() > 0) names.add(name.toString());
        }
        return names;
    }

    public static List<String> authorsFromLabel(String label) {
        if (label == null || label.isEmpty()) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        for (String part : label.split(",")) {
            String name = part.trim();
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }

    private static String archiveForRecord(String path) {
        String base = normalizePath(path.substring(0, path.length() - 4));
        return endsWith(base, ".zip") || endsWith(base, ".rar") ? base : base + ".zip";
    }

    private static boolean endsWith(String value, String suffix) {
        return value.regionMatches(true, value.length() - suffix.length(), suffix, 0, suffix.length());
    }

    private static String basename(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String normalizePath(String path) {
        return path.replace('\\', '/');
    }

    private static final class LineReader {
        private final InputStreamReader input;
        private final char[] buffer = new char[16 * 1024];
        private int offset;
        private int limit;
        private boolean atStart = true;

        LineReader(InputStream input) {
            this.input = new InputStreamReader(input, StandardCharsets.UTF_8);
        }

        String readLine() throws IOException {
            StringBuilder pending = null;
            while (true) {
                if (offset == limit) {
                    limit = input.read(buffer);
                    offset = 0;
                    if (limit < 0) {
                        limit = 0;
                        return pending == null ? null : finish(pending.toString());
                    }
                }
                int start = offset;
                while (offset < limit && buffer[offset] != '\n') {
                    offset++;
                }
                if (pending == null && offset < limit) {
                    String line = new String(buffer, start, offset - start);
                    offset++;
                    return finish(line);
                }
                if (pending == null) {
                    pending = new StringBuilder();
                }
                if (pending.length() + offset - start > MAX_LINE_LENGTH) {
                    throw new IOException("Запись каталога INPX слишком длинная.");
                }
                pending.append(buffer, start, offset - start);
                if (offset < limit) {
                    offset++;
                    return finish(pending.toString());
                }
            }
        }

        private String finish(String line) {
            int start = atStart && !line.isEmpty() && line.charAt(0) == '\uFEFF' ? 1 : 0;
            int end = line.endsWith("\r") ? line.length() - 1 : line.length();
            atStart = false;
            return line.substring(start, end);
        }
    }
}
