package ru.knigotor.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** ISO 9660 and Joliet directory access over a byte range, with no temporary disk image. */
public final class SparseIso {
    private static final int SECTOR_SIZE = 2048;
    private static final int DESCRIPTOR_START = 16;
    private static final int MAX_DESCRIPTORS = 128;
    private static final int MAX_DEPTH = 48;
    private static final int MAX_RECORDS = 250_000;
    private static final int MAX_DIRECTORY_BYTES = 64 * 1024 * 1024;
    private static final int MAX_EXTENTS = 4096;
    private static final int DIRECTORY = 2;
    private static final int ASSOCIATED = 4;
    private static final int CONTINUED = 128;

    private SparseIso() {
    }

    public static final class Entry {
        public final String path;
        public final long offset;
        public final long size;

        private final List<Extent> extents;

        private Entry(String path, List<Extent> extents) {
            this.path = path;
            this.extents = Collections.unmodifiableList(new ArrayList<>(extents));
            offset = extents.get(0).offset;
            long length = 0;
            for (Extent extent : extents) length += extent.size;
            size = length;
        }

        /** Translate file-relative ranges, including files occupying multiple extents. */
        public SparseZip.Range range(SparseZip.Range iso) {
            return (position, bytes, start, count) -> {
                requireRange(position, count, size);
                if (start < 0 || start > bytes.length - count) {
                    throw new IndexOutOfBoundsException("Некорректная граница буфера ISO.");
                }
                if (count == 0) return;
                for (Extent extent : extents) {
                    if (position >= extent.size) {
                        position -= extent.size;
                        continue;
                    }
                    int length = (int) Math.min(count, extent.size - position);
                    iso.read(extent.offset + position, bytes, start, length);
                    start += length;
                    count -= length;
                    if (count == 0) return;
                    position = 0;
                }
                throw new EOFException("Не найден диапазон файла в образе ISO.");
            };
        }

        public void copy(SparseZip.Range iso, OutputStream output) throws IOException {
            SparseZip.Range entry = range(iso);
            byte[] buffer = new byte[64 * 1024];
            for (long position = 0; position < size; ) {
                int count = (int) Math.min(buffer.length, size - position);
                entry.read(position, buffer, 0, count);
                output.write(buffer, 0, count);
                position += count;
            }
        }
    }

    public static List<Entry> entries(SparseZip.Range iso, long isoLength) throws IOException {
        Volume volume = readVolume(iso, isoLength);
        Reader reader = new Reader(iso, volume);
        reader.walk("", volume.root, 0);
        return Collections.unmodifiableList(reader.entries);
    }

    /**
     * Match the full path first. MyHomeLib indices may identify an archive by its basename.
     * A basename or insensitive match is accepted only when it is unambiguous.
     */
    public static Entry find(List<Entry> entries, String path) {
        String wanted = path.replace('\\', '/');
        Entry exact = null;
        Entry insensitive = null;
        Entry basename = null;
        boolean duplicateExact = false;
        boolean duplicateInsensitive = false;
        boolean duplicateBasename = false;
        String wantedName = name(wanted);
        for (Entry entry : entries) {
            if (entry.path.equals(wanted)) {
                duplicateExact |= exact != null;
                exact = entry;
            }
            if (entry.path.equalsIgnoreCase(wanted)) {
                duplicateInsensitive |= insensitive != null;
                insensitive = entry;
            }
            if (name(entry.path).equalsIgnoreCase(wantedName)) {
                duplicateBasename |= basename != null;
                basename = entry;
            }
        }
        if (exact != null) return duplicateExact ? null : exact;
        if (insensitive != null) return duplicateInsensitive ? null : insensitive;
        return duplicateBasename ? null : basename;
    }

    private static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static Volume readVolume(SparseZip.Range iso, long length) throws IOException {
        byte[] buffer = new byte[SECTOR_SIZE];
        Volume primary = null;
        Volume unicode = null;
        boolean udf = false;
        boolean terminated = false;
        for (int slot = DESCRIPTOR_START; slot < DESCRIPTOR_START + MAX_DESCRIPTORS; slot++) {
            long offset = (long) slot * SECTOR_SIZE;
            if (offset > length - SECTOR_SIZE) break;
            iso.read(offset, buffer, 0, buffer.length);
            String identifier = new String(buffer, 1, 5, StandardCharsets.US_ASCII);
            if (identifier.equals("NSR02") || identifier.equals("NSR03")) udf = true;
            if (!identifier.equals("CD001") || unsigned(buffer[6]) != 1) continue;
            int type = unsigned(buffer[0]);
            if (type == 255) {
                terminated = true;
                break;
            }
            if (type == 1 && primary == null) primary = volume(buffer, length, 0);
            if (type == 2) {
                int level = jolietLevel(buffer);
                if (level > 0 && (unicode == null || level > unicode.jolietLevel)) {
                    unicode = volume(buffer, length, level);
                }
            }
        }
        if (primary == null && unicode == null && udf) {
            throw new IOException("Образ использует только UDF. Для выборочного чтения нужен ISO 9660 или Joliet.");
        }
        if (!terminated || (primary == null && unicode == null)) {
            throw format("Не найден каталог ISO 9660 или Joliet.");
        }
        return unicode != null ? unicode : primary;
    }

    private static int jolietLevel(byte[] buffer) {
        if (buffer[88] != '%' || buffer[89] != '/') return 0;
        switch (buffer[90]) {
            case '@': return 1;
            case 'C': return 2;
            case 'E': return 3;
            default: return 0;
        }
    }

    private static Volume volume(byte[] buffer, long available, int jolietLevel) throws IOException {
        int blockSize = both16(buffer, 128);
        if (blockSize < 512 || blockSize > SECTOR_SIZE || Integer.bitCount(blockSize) != 1) {
            throw format("Некорректный размер блока ISO.");
        }
        if (both16(buffer, 120) != 1 || both16(buffer, 124) != 1) {
            throw format("Многотомные образы ISO не поддерживаются.");
        }
        long length = both32(buffer, 80) * blockSize;
        if (length <= (long) DESCRIPTOR_START * SECTOR_SIZE || length > available) {
            throw format("Образ ISO обрезан или повреждён.");
        }
        int size = unsigned(buffer[156]);
        if (size < 34 || size > buffer.length - 156
                || (unsigned(buffer[181]) & (DIRECTORY | CONTINUED)) != DIRECTORY) {
            throw format("Некорректная корневая папка ISO.");
        }
        return new Volume(blockSize, length, jolietLevel, extent(buffer, 156, blockSize, length));
    }

    private static Extent extent(byte[] row, int at, int blockSize, long volumeSize) throws IOException {
        long offset = (both32(row, at + 2) + unsigned(row[at + 1])) * blockSize;
        long size = both32(row, at + 10);
        if (both16(row, at + 28) != 1 || row[at + 26] != 0 || row[at + 27] != 0) {
            throw format("Образ ISO содержит распределённые по томам или чередующиеся файлы.");
        }
        requireRange(offset, size, volumeSize);
        return new Extent(offset, size);
    }

    private static final class Reader {
        final SparseZip.Range source;
        final Volume volume;
        final List<Entry> entries = new ArrayList<>();
        final Set<Long> active = new HashSet<>();
        int recordCount;
        long directoryBytes;

        Reader(SparseZip.Range source, Volume volume) {
            this.source = source;
            this.volume = volume;
        }

        void walk(String parent, Extent folder, int depth) throws IOException {
            if (depth > MAX_DEPTH || !active.add(folder.offset)
                    || folder.size > MAX_DIRECTORY_BYTES - directoryBytes) {
                throw format("Слишком большой каталог ISO или циклическая ссылка.");
            }
            directoryBytes += folder.size;
            byte[] block = new byte[volume.blockSize];
            List<Extent> continued = new ArrayList<>();
            String continuedName = null;
            for (long position = 0; position < folder.size; ) {
                int length = (int) Math.min(block.length, folder.size - position);
                source.read(folder.offset + position, block, 0, length);
                position += length;
                for (int at = 0; at < length; ) {
                    int rowLength = unsigned(block[at]);
                    if (rowLength == 0) break;
                    if (rowLength < 34 || rowLength > length - at || ++recordCount > MAX_RECORDS) {
                        throw format("Некорректная запись каталога ISO или слишком много файлов.");
                    }
                    int idLength = unsigned(block[at + 32]);
                    if (idLength == 0 || idLength > rowLength - 33) {
                        throw format("Повреждено имя файла в каталоге ISO.");
                    }
                    int flags = unsigned(block[at + 25]);
                    boolean special = idLength == 1 && unsigned(block[at + 33]) < 2;
                    if (!special && (flags & ASSOCIATED) == 0) {
                        String filename = filename(block, at, idLength, rowLength);
                        if (filename != null) {
                            Extent part = extent(block, at, volume.blockSize, volume.length);
                            String path = parent.isEmpty() ? filename : parent + '/' + filename;
                            if ((flags & DIRECTORY) != 0) {
                                if (continuedName != null || (flags & CONTINUED) != 0) throw multiExtent();
                                walk(path, part, depth + 1);
                            } else if ((flags & CONTINUED) != 0 || continuedName != null) {
                                if (continuedName == null) continuedName = path;
                                if (!continuedName.equals(path) || continued.size() == MAX_EXTENTS) {
                                    throw multiExtent();
                                }
                                continued.add(part);
                                if ((flags & CONTINUED) == 0) {
                                    entries.add(new Entry(path, continued));
                                    continued.clear();
                                    continuedName = null;
                                }
                            } else {
                                entries.add(new Entry(path, Collections.singletonList(part)));
                            }
                        }
                    }
                    at += rowLength;
                }
            }
            if (continuedName != null) throw multiExtent();
            active.remove(folder.offset);
        }

        private String filename(byte[] block, int at, int idLength, int rowLength) throws IOException {
            if (volume.jolietLevel > 0 && (idLength & 1) != 0) {
                throw format("Некорректное имя файла Joliet.");
            }
            String basename = new String(block, at + 33, idLength, volume.jolietLevel > 0
                    ? StandardCharsets.UTF_16BE : StandardCharsets.ISO_8859_1);
            int version = basename.lastIndexOf(';');
            if (version >= 0 && version + 1 < basename.length()
                    && basename.substring(version + 1).matches("[0-9]+")) {
                basename = basename.substring(0, version);
            }
            if (basename.endsWith(".")) basename = basename.substring(0, basename.length() - 1);
            if (volume.jolietLevel == 0) {
                byte[] alternate = localRockRidgeName(block, at, idLength, rowLength);
                if (alternate == null) return null;
                if (alternate.length > 0) basename = new String(alternate, StandardCharsets.UTF_8);
            }
            if (basename.isEmpty() || basename.equals(".") || basename.equals("..")
                    || basename.indexOf('/') >= 0 || basename.indexOf('\\') >= 0
                    || basename.indexOf('\0') >= 0) {
                throw format("Недопустимое имя файла в ISO.");
            }
            return basename;
        }
    }

    /** Empty result uses the ISO name. Null indicates a Rock Ridge symlink. */
    private static byte[] localRockRidgeName(byte[] block, int at, int idLength, int rowLength) {
        int end = at + rowLength;
        ByteArrayOutputStream name = new ByteArrayOutputStream();
        boolean continued = false;
        int offset = at + 33 + idLength + ((idLength & 1) == 0 ? 1 : 0);
        while (offset + 4 <= end) {
            int size = unsigned(block[offset + 2]);
            if (size < 4 || size > end - offset || block[offset + 3] != 1) break;
            byte a = block[offset];
            byte b = block[offset + 1];
            if (a == 'S' && b == 'T') break;
            if (a == 'S' && b == 'L') return null;
            if (a == 'N' && b == 'M' && size >= 5) {
                int flags = unsigned(block[offset + 4]);
                if ((flags & ~1) == 0 && (name.size() == 0 || continued)) {
                    name.write(block, offset + 5, size - 5);
                    continued = (flags & 1) != 0;
                }
            }
            offset += size;
        }
        return continued ? new byte[0] : name.toByteArray();
    }

    private static int unsigned(byte value) {
        return value & 255;
    }

    private static int both16(byte[] data, int at) throws IOException {
        int little = unsigned(data[at]) | (unsigned(data[at + 1]) << 8);
        int big = (unsigned(data[at + 2]) << 8) | unsigned(data[at + 3]);
        if (little != big) throw format("Повреждено числовое поле ISO.");
        return little;
    }

    private static long both32(byte[] data, int at) throws IOException {
        long little = 0;
        long big = 0;
        for (int index = 0; index < 4; index++) {
            little |= (long) unsigned(data[at + index]) << (index * 8);
            big = (big << 8) | unsigned(data[at + 4 + index]);
        }
        if (little != big) throw format("Повреждено числовое поле ISO.");
        return little;
    }

    private static void requireRange(long offset, long size, long length) throws IOException {
        if (size < 0 || offset < 0 || size > length || offset > length - size) {
            throw new EOFException("Файл выходит за пределы образа ISO.");
        }
    }

    private static IOException multiExtent() {
        return format("Повреждено описание нескольких областей файла ISO.");
    }

    private static IOException format(String message) {
        return new IOException(message);
    }

    private static final class Extent {
        final long offset;
        final long size;

        Extent(long offset, long size) {
            this.offset = offset;
            this.size = size;
        }
    }

    private static final class Volume {
        final int blockSize;
        final long length;
        final int jolietLevel;
        final Extent root;

        Volume(int blockSize, long length, int jolietLevel, Extent root) {
            this.blockSize = blockSize;
            this.length = length;
            this.jolietLevel = jolietLevel;
            this.root = root;
        }
    }
}
