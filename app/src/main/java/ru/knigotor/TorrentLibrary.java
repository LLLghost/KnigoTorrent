package ru.knigotor;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SparseIso;
import ru.knigotor.core.SparseZip;
import ru.knigotor.core.TorrentCollectionImport;
import ru.knigotor.core.TorrentMeta;
import ru.knigotor.core.TorrentRanges;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class TorrentLibrary {
    interface Ranges {
        TorrentRanges open(Part part) throws IOException;
    }

    static final class Part {
        final TorrentMeta meta;
        final File file;

        Part(TorrentMeta meta, File file) {
            this.meta = meta;
            this.file = file;
        }
    }

    static final class Member {
        final Part part;
        final TorrentMeta.Entry outer;
        final SparseIso.Entry inner;
        final String path;
        final long size;

        Member(Part part, TorrentMeta.Entry outer, SparseIso.Entry inner) {
            this.part = part;
            this.outer = outer;
            this.inner = inner;
            path = inner == null ? outer.path : inner.path;
            size = inner == null ? outer.size : inner.size;
        }

        String name() {
            return path.substring(path.lastIndexOf('/') + 1);
        }

        SparseZip.Range range(TorrentRanges data) {
            SparseZip.Range outerRange = (offset, bytes, start, length) -> {
                if (offset < 0 || length < 0 || offset > outer.size - length) {
                    throw new IOException("Диапазон выходит за пределы файла.");
                }
                data.read(outer.offset + offset, bytes, start, length);
            };
            return inner == null ? outerRange : inner.range(outerRange);
        }

        InputStream stream(TorrentRanges data) {
            SparseZip.Range reader = range(data);
            return new InputStream() {
                private long offset;
                private final byte[] one = new byte[1];

                @Override public int read() throws IOException {
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
                }

                @Override public int read(byte[] bytes, int start, int length) throws IOException {
                    if (start < 0 || length < 0 || start > bytes.length - length) throw new IndexOutOfBoundsException();
                    if (length == 0) return 0;
                    if (offset >= size) return -1;
                    int count = (int) Math.min(length, size - offset);
                    reader.read(offset, bytes, start, count);
                    offset += count;
                    return count;
                }
            };
        }

        void copy(TorrentRanges data, OutputStream output) throws IOException {
            if (inner == null) data.copy(outer, output);
            else inner.copy((offset, bytes, start, length) ->
                    data.read(outer.offset + offset, bytes, start, length), output);
        }

        String token() {
            return part.meta.key + ":" + outer.path + (inner == null ? "" : ":" + inner.path);
        }
    }

    final SourceRegistry.Source source;
    final Part primary;
    private final List<Member> members = new ArrayList<>();
    private final List<Member> images = new ArrayList<>();
    private final Map<String, List<Member>> direct = new LinkedHashMap<>();
    private final List<Inpx.Book> directBooks = new ArrayList<>();
    private List<Member> contents;
    private volatile ImageCatalog imageCatalog;

    TorrentLibrary(SourceRegistry.Source source, File directory) throws IOException {
        this.source = source;
        Part main = null;
        Set<String> seen = new HashSet<>();
        for (String key : source.parts) {
            if (!key.matches("[a-f0-9]{40}|[a-f0-9]{64}")) throw new IOException("Повреждён идентификатор раздачи.");
            File file = new File(directory, key + ".torrent");
            TorrentMeta meta = TorrentMeta.load(file);
            if (key.length() == 40 && !key.equals(meta.key)) throw new IOException("Раздача не совпадает с сохранённым источником.");
            if (!seen.add(meta.key)) continue;
            Part part = new Part(meta, file);
            // A magnet-only source receives a stable catalog key when its first part arrives.
            if (main == null || meta.key.equals(source.id)
                    || (!source.id.startsWith("magnet-") && !main.meta.key.equals(source.id)
                    && meta.totalBytes > main.meta.totalBytes)) main = part;
            for (TorrentMeta.Entry entry : meta.entries) {
                if (entry.pad) continue;
                Member member = new Member(part, entry, null);
                members.add(member);
                if (lower(member.path).endsWith(".iso")) images.add(member);
            }
            for (TorrentCollectionImport.DirectBook title : TorrentCollectionImport.directEntries(meta)) {
                Inpx.Book original = title.book;
                String id = part.meta.key + "/" + original.file;
                List<Member> files = new ArrayList<>();
                for (TorrentMeta.Entry entry : title.parts) files.add(new Member(part, entry, null));
                direct.put(id, files);
                directBooks.add(new Inpx.Book(original.title, original.author, original.series, original.genre,
                        original.language, "", id, original.size, original.seriesNumber, original.rawAuthors));
            }
        }
        if (main == null) throw new IOException("У источника ещё нет метаданных BitTorrent.");
        primary = main;
    }

    List<Inpx.Book> directBooks() {
        return Collections.unmodifiableList(directBooks);
    }

    boolean hasBookRoute(Inpx.Book book) {
        if (direct.containsKey(book.file)) return true;
        if (book.archive.isEmpty()) {
            for (Member image : images) {
                if (book.file.startsWith(imagePrefix(image))) return true;
            }
            return false;
        }
        return !images.isEmpty() || !findMembers(members, book.archive).isEmpty();
    }

    /** Use when an image has no INPX: its native book and audio files can be indexed by name. */
    List<Inpx.Book> directBooks(Ranges opener) throws IOException {
        if (images.isEmpty()) return directBooks();
        List<Inpx.Book> result = new ArrayList<>(directBooks);
        result.addAll(imageCatalog(opener).books);
        return Collections.unmodifiableList(result);
    }

    List<Member> direct(String file) {
        List<Member> result = direct.get(file);
        ImageCatalog image = imageCatalog;
        if (result == null && image != null) result = image.routes.get(file);
        return result == null ? Collections.emptyList() : result;
    }

    /** Restore a native ISO entry's offsets from its persisted path after an app restart. */
    List<Member> direct(String file, Ranges opener) throws IOException {
        List<Member> result = direct(file);
        if (!result.isEmpty() || imageCatalog != null) return result;
        for (Member image : images) {
            if (file.startsWith(imagePrefix(image))) {
                imageCatalog(opener);
                return direct(file);
            }
        }
        return result;
    }

    boolean hasImages() {
        return !images.isEmpty();
    }

    List<Member> indices(Ranges opener, boolean includeImages) throws IOException {
        List<Member> result = new ArrayList<>();
        for (Member member : members) {
            if (lower(member.path).endsWith(".inpx")) result.add(member);
        }
        if (includeImages) {
            for (Member member : insideImages(opener)) {
                if (lower(member.path).endsWith(".inpx")) result.add(member);
            }
        }
        result.sort((one, two) -> Integer.compare(indexRank(one), indexRank(two)));
        return result;
    }

    List<Member> archives(String path, Ranges opener) throws IOException {
        List<Member> outer = findMembers(members, path);
        if (!outer.isEmpty() || images.isEmpty()) return outer;
        return findMembers(insideImages(opener), path);
    }

    boolean onlyDirectFiles() {
        if (!images.isEmpty() || directBooks.isEmpty()) return false;
        for (Member item : members) {
            String ext = BookMedia.extension(item.path);
            if (ext.equals("inpx") || ext.equals("zip") || ext.equals("rar")) return false;
        }
        return true;
    }

    private synchronized List<Member> insideImages(Ranges opener) throws IOException {
        if (images.isEmpty()) return Collections.emptyList();
        if (contents != null) return contents;
        List<Member> found = new ArrayList<>();
        for (Member image : images) {
            try (TorrentRanges ranges = opener.open(image.part)) {
                for (SparseIso.Entry entry : SparseIso.entries(image.range(ranges), image.size)) {
                    found.add(new Member(image.part, image.outer, entry));
                }
            }
        }
        contents = found;
        return found;
    }

    private synchronized ImageCatalog imageCatalog(Ranges opener) throws IOException {
        if (imageCatalog != null) return imageCatalog;
        Map<TorrentMeta.Entry, Map<String, Member>> images = new LinkedHashMap<>();
        for (Member member : insideImages(opener)) {
            Map<String, Member> files = images.computeIfAbsent(member.outer, ignored -> new LinkedHashMap<>());
            // Repeated paths have ambiguous extents and cannot identify a single book.
            files.put(member.path, files.containsKey(member.path) ? null : member);
        }
        List<Inpx.Book> books = new ArrayList<>();
        Map<String, List<Member>> routes = new LinkedHashMap<>();
        for (Map<String, Member> files : images.values()) {
            List<SparseIso.Entry> entries = new ArrayList<>();
            for (Member member : files.values()) {
                if (member != null) entries.add(member.inner);
            }
            for (TorrentCollectionImport.DirectBook title : TorrentCollectionImport.directImageEntries(entries)) {
                Inpx.Book original = title.book;
                String id = imagePrefix(files.get(original.file)) + original.file;
                List<Member> parts = new ArrayList<>();
                for (TorrentMeta.Entry entry : title.parts) parts.add(files.get(entry.path));
                if (routes.putIfAbsent(id, Collections.unmodifiableList(parts)) == null) {
                    books.add(new Inpx.Book(original.title, original.author, original.series, original.genre,
                            original.language, "", id, original.size, original.seriesNumber, original.rawAuthors));
                }
            }
        }
        imageCatalog = new ImageCatalog(books, routes);
        return imageCatalog;
    }

    private static String imagePrefix(Member member) {
        return member.part.meta.key + "/" + member.outer.path + "/";
    }

    private static final class ImageCatalog {
        final List<Inpx.Book> books;
        final Map<String, List<Member>> routes;

        ImageCatalog(List<Inpx.Book> books, Map<String, List<Member>> routes) {
            this.books = books;
            this.routes = routes;
        }
    }

    private static int indexRank(Member member) {
        String label = lower(member.name());
        if (label.contains("local")) return 0;
        if (label.contains("mhl") || label.equals("bookz.inpx")) return 1;
        if (label.contains("flib")) return 2;
        return 3;
    }

    private static List<Member> findMembers(List<Member> candidates, String path) {
        String target = lower(path).replace('\\', '/');
        String name = target.substring(target.lastIndexOf('/') + 1);
        List<Member> exact = new ArrayList<>();
        List<Member> basename = new ArrayList<>();
        // Add-ons in a group overlay older file sets. The caller tries an older archive
        // only if an update does not contain the requested member.
        for (int i = candidates.size() - 1; i >= 0; i--) {
            Member candidate = candidates.get(i);
            if (lower(candidate.path).equals(target)) exact.add(candidate);
            else if (lower(candidate.name()).equals(name)) basename.add(candidate);
        }
        if (!exact.isEmpty()) {
            exact.addAll(basename);
            return exact;
        }
        if (!basename.isEmpty()) return basename;
        if (name.endsWith(".zip")) {
            return findMembers(candidates, target.substring(0, target.length() - 4) + ".rar");
        }
        return Collections.emptyList();
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
