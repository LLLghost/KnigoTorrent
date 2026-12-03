package ru.knigotor.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

public final class SparseZip {
    private static final int END_HEADER_SIZE = 22;
    private static final int CENTRAL_HEADER_SIZE = 46;
    private static final int LOCAL_HEADER_SIZE = 30;
    private static final int BUFFER_SIZE = 32 * 1024;
    private static final long UINT_MAX = 0xffffffffL;
    private static final int USHORT_MAX = 0xffff;
    private static final int ENCRYPTED = 1 | (1 << 6) | (1 << 13);
    private static final Charset ZIP_LEGACY_CHARSET = Charset.isSupported("IBM437")
            ? Charset.forName("IBM437") : StandardCharsets.ISO_8859_1;

    private SparseZip() {
    }

    public interface Range {
        void read(long offset, byte[] dest, int offsetInDest, int length) throws IOException;
    }

    /** Distinguishes an index miss from a damaged or unavailable archive. */
    public static final class EntryNotFoundException extends IOException {
        private static final long serialVersionUID = 1L;

        private EntryNotFoundException(String name) { super("Книга " + name + " не найдена в ZIP."); }
    }

    /**
     * Reads just the archive ranges needed to find and extract one entry.
     * The caller owns the output stream and should discard partial output on failure.
     */
    public static void extract(Range source, long archiveSize, String entryName, OutputStream output)
            throws IOException {
        try (InputStream input = openEntry(source, archiveSize, entryName)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            for (int length; (length = input.read(buffer)) != -1; ) {
                output.write(buffer, 0, length);
            }
        }
    }

    /**
     * Opens a selected entry and streams its body on demand. Reading to the end verifies its size
     * and CRC. Closing an entry early releases the decompressor without reading the remaining data.
     */
    public static InputStream openEntry(Range source, long archiveSize, String entryName)
            throws IOException {
        Directory directory = readDirectory(source, archiveSize);
        Entry entry = findEntry(source, directory, entryName.replace('\\', '/'));
        if (entry == null) {
            throw new EntryNotFoundException(entryName);
        }
        if ((entry.flags & ENCRYPTED) != 0) {
            throw new IOException("Запись ZIP зашифрована.");
        }
        requireRange(entry.localOffset, LOCAL_HEADER_SIZE, directory.offset);
        byte[] local = readBytes(source, entry.localOffset, LOCAL_HEADER_SIZE);
        if (u32(local, 0) != 0x04034b50L || u16(local, 8) != entry.method
                || (u16(local, 6) & ENCRYPTED) != 0) {
            throw new IOException("Повреждён локальный заголовок записи ZIP.");
        }
        long localHeaderSize = LOCAL_HEADER_SIZE + u16(local, 26) + u16(local, 28);
        requireRange(entry.localOffset, localHeaderSize, directory.offset);
        long dataOffset = entry.localOffset + localHeaderSize;
        requireRange(dataOffset, entry.compressedSize, directory.offset);

        switch (entry.method) {
            case 0:
                if (entry.compressedSize != entry.size) {
                    throw new IOException("Повреждён размер несжатой записи ZIP.");
                }
                return new CheckedInput(new EntryRange(source, dataOffset, entry.size, false),
                        entry, null);
            case 8:
                EntryRange raw = new EntryRange(source, dataOffset, entry.compressedSize, true);
                Inflater inflater = new Inflater(true);
                return new CheckedInput(new InflaterInputStream(raw, inflater, 8 * 1024),
                        entry, inflater);
            default:
                throw new IOException("Метод сжатия ZIP " + entry.method + " не поддерживается.");
        }
    }

    private static Directory readDirectory(Range source, long archiveSize) throws IOException {
        requireRange(0, END_HEADER_SIZE, archiveSize);
        // Most ZIP archives have no comment. Probing the exact footer first avoids requesting
        // a whole neighboring torrent piece when the archive ends near a piece boundary.
        int previous = 0;
        int[] probes = { END_HEADER_SIZE, END_HEADER_SIZE + 4096, END_HEADER_SIZE + USHORT_MAX };
        for (int probe : probes) {
            int tailLength = (int) Math.min(archiveSize, probe);
            if (tailLength == previous) continue;
            Directory directory = scanTail(source, archiveSize, tailLength);
            if (directory != null) return directory;
            previous = tailLength;
        }
        throw new IOException("Не найдено оглавление ZIP.");
    }

    private static Directory scanTail(Range source, long archiveSize, int tailLength) throws IOException {
        long tailOffset = archiveSize - tailLength;
        byte[] tail = readBytes(source, tailOffset, tailLength);
        for (int index = tail.length - END_HEADER_SIZE; index >= 0; index--) {
            if (u32(tail, index) != 0x06054b50L
                    || index + END_HEADER_SIZE + u16(tail, index + 20) != tail.length) {
                continue;
            }
            int disk = u16(tail, index + 4);
            int directoryDisk = u16(tail, index + 6);
            int diskEntries = u16(tail, index + 8);
            int entries = u16(tail, index + 10);
            long size = u32(tail, index + 12);
            long offset = u32(tail, index + 16);
            long endOffset = tailOffset + index;
            if (disk == USHORT_MAX || directoryDisk == USHORT_MAX || diskEntries == USHORT_MAX
                    || entries == USHORT_MAX || size == UINT_MAX || offset == UINT_MAX) {
                return readZip64Directory(source, endOffset);
            }
            if (disk != 0 || directoryDisk != 0 || diskEntries != entries) {
                throw new IOException("Многотомные ZIP не поддерживаются.");
            }
            return new Directory(offset, size, entries, endOffset);
        }
        return null;
    }

    private static Directory readZip64Directory(Range source, long endOffset) throws IOException {
        long locatorOffset = endOffset - 20;
        requireRange(locatorOffset, 20, endOffset);
        byte[] locator = readBytes(source, locatorOffset, 20);
        if (u32(locator, 0) != 0x07064b50L) {
            throw new IOException("Не найден указатель оглавления ZIP64.");
        }
        if (u32(locator, 4) != 0 || u32(locator, 16) != 1) {
            throw new IOException("Многотомные ZIP64 не поддерживаются.");
        }
        long recordOffset = u64(locator, 8);
        requireRange(recordOffset, 56, locatorOffset);
        byte[] record = readBytes(source, recordOffset, 56);
        if (u32(record, 0) != 0x06064b50L) {
            throw new IOException("Повреждён заголовок оглавления ZIP64.");
        }
        long recordSize = u64(record, 4);
        if (recordSize < 44) {
            throw new IOException("Повреждён размер заголовка оглавления ZIP64.");
        }
        requireRange(recordOffset + 12, recordSize, locatorOffset);
        long entries = u64(record, 32);
        if (u32(record, 16) != 0 || u32(record, 20) != 0 || u64(record, 24) != entries) {
            throw new IOException("Многотомные ZIP64 не поддерживаются.");
        }
        return new Directory(u64(record, 48), u64(record, 40), entries, recordOffset);
    }

    private static Entry findEntry(Range source, Directory directory, String wanted)
            throws IOException {
        if (wanted.isEmpty() || wanted.endsWith("/")) {
            throw new IOException("Некорректное имя книги в каталоге.");
        }
        DirectoryReader reader = new DirectoryReader(source, directory);
        byte[] header = new byte[CENTRAL_HEADER_SIZE];
        Entry fallback = null;
        int fallbackRank = 0;
        boolean ambiguous = false;
        for (long index = 0; index < directory.entries; index++) {
            reader.read(header);
            if (u32(header, 0) != 0x02014b50L) {
                throw new IOException("Повреждена запись оглавления ZIP.");
            }
            int flags = u16(header, 8);
            byte[] nameBytes = new byte[u16(header, 28)];
            int extraLength = u16(header, 30);
            int commentLength = u16(header, 32);
            reader.read(nameBytes);
            Charset charset = (flags & (1 << 11)) != 0 ? StandardCharsets.UTF_8 : ZIP_LEGACY_CHARSET;
            String name = new String(nameBytes, charset).replace('\\', '/');
            int rank = matchRank(name, wanted);
            if (rank == 3 || rank > fallbackRank) {
                Entry entry = readEntry(reader, header, extraLength);
                if (rank == 3) {
                    return entry;
                }
                fallback = entry;
                fallbackRank = rank;
                ambiguous = false;
                reader.skip(commentLength);
            } else {
                if (rank > 0 && rank == fallbackRank) {
                    ambiguous = true;
                }
                reader.skip(extraLength + commentLength);
            }
        }
        if (ambiguous) {
            throw new IOException("В ZIP найдено несколько записей с именем " + wanted + ".");
        }
        return fallback;
    }

    private static int matchRank(String name, String wanted) {
        if (name.equals(wanted)) {
            return 3;
        }
        if (name.equalsIgnoreCase(wanted)) {
            return 2;
        }
        int slash = name.lastIndexOf('/');
        if (slash >= 0 && wanted.indexOf('/') < 0 && name.substring(slash + 1).equalsIgnoreCase(wanted)) {
            return 1;
        }
        return 0;
    }

    private static Entry readEntry(DirectoryReader reader, byte[] header, int extraLength)
            throws IOException {
        long compressedSize = u32(header, 20);
        long size = u32(header, 24);
        long localOffset = u32(header, 42);
        long disk = u16(header, 34);
        if (size == UINT_MAX || compressedSize == UINT_MAX || localOffset == UINT_MAX
                || disk == USHORT_MAX) {
            byte[] extra = new byte[extraLength];
            reader.read(extra);
            int start = findZip64Extra(extra);
            int end = start + u16(extra, start - 2);
            if (size == UINT_MAX) {
                requireRange(start, 8, end);
                size = u64(extra, start);
                start += 8;
            }
            if (compressedSize == UINT_MAX) {
                requireRange(start, 8, end);
                compressedSize = u64(extra, start);
                start += 8;
            }
            if (localOffset == UINT_MAX) {
                requireRange(start, 8, end);
                localOffset = u64(extra, start);
                start += 8;
            }
            if (disk == USHORT_MAX) {
                requireRange(start, 4, end);
                disk = u32(extra, start);
            }
        } else {
            reader.skip(extraLength);
        }
        if (disk != 0) {
            throw new IOException("Запись ZIP находится в другом томе.");
        }
        return new Entry(u16(header, 8), u16(header, 10), u32(header, 16), compressedSize,
                size, localOffset);
    }

    private static int findZip64Extra(byte[] extra) throws IOException {
        int offset = 0;
        while (offset + 4 <= extra.length) {
            int length = u16(extra, offset + 2);
            requireRange(offset + 4, length, extra.length);
            if (u16(extra, offset) == 1) {
                return offset + 4;
            }
            offset += 4 + length;
        }
        throw new IOException("Отсутствуют дополнительные поля записи ZIP64.");
    }

    private static byte[] readBytes(Range source, long offset, int length) throws IOException {
        byte[] bytes = new byte[length];
        source.read(offset, bytes, 0, length);
        return bytes;
    }

    private static void requireRange(long offset, long length, long limit) throws IOException {
        if (offset < 0 || length < 0 || limit < 0 || offset > limit - length) {
            throw new EOFException("Смещение или размер записи выходит за границы ZIP.");
        }
    }

    private static int u16(byte[] bytes, int index) {
        return (bytes[index] & 0xff) | ((bytes[index + 1] & 0xff) << 8);
    }

    private static long u32(byte[] bytes, int index) {
        return u16(bytes, index) | ((long) u16(bytes, index + 2) << 16);
    }

    private static long u64(byte[] bytes, int index) throws IOException {
        long high = u32(bytes, index + 4);
        if (high > Integer.MAX_VALUE) {
            throw new IOException("Размер или смещение ZIP64 превышает допустимое значение.");
        }
        return u32(bytes, index) | (high << 32);
    }

    private static final class Directory {
        final long offset;
        final long size;
        final long entries;

        Directory(long offset, long size, long entries, long endOffset) throws IOException {
            requireRange(offset, size, endOffset);
            if (entries > size / CENTRAL_HEADER_SIZE) {
                throw new IOException("Число записей превышает размер оглавления ZIP.");
            }
            this.offset = offset;
            this.size = size;
            this.entries = entries;
        }
    }

    private static final class DirectoryReader {
        private final Range source;
        private final long end;
        private final byte[] buffer = new byte[BUFFER_SIZE];
        private long position;
        private long bufferOffset;
        private int bufferLength;

        DirectoryReader(Range source, Directory directory) {
            this.source = source;
            this.position = directory.offset;
            this.end = directory.offset + directory.size;
        }

        void read(byte[] dest) throws IOException {
            requireRange(position, dest.length, end);
            int offset = 0;
            while (offset < dest.length) {
                if (position < bufferOffset || position >= bufferOffset + bufferLength) {
                    bufferOffset = position;
                    bufferLength = (int) Math.min(end - position, buffer.length);
                    source.read(bufferOffset, buffer, 0, bufferLength);
                }
                int inBuffer = (int) (position - bufferOffset);
                int count = Math.min(dest.length - offset, bufferLength - inBuffer);
                System.arraycopy(buffer, inBuffer, dest, offset, count);
                position += count;
                offset += count;
            }
        }

        void skip(int length) throws IOException {
            requireRange(position, length, end);
            position += length;
        }
    }

    private static final class Entry {
        final int flags;
        final int method;
        final long crc;
        final long compressedSize;
        final long size;
        final long localOffset;

        Entry(int flags, int method, long crc, long compressedSize, long size, long localOffset) {
            this.flags = flags;
            this.method = method;
            this.crc = crc;
            this.compressedSize = compressedSize;
            this.size = size;
            this.localOffset = localOffset;
        }
    }

    private static final class EntryRange extends InputStream {
        private final Range source;
        private final byte[] oneByte = new byte[1];
        private long offset;
        private long remaining;
        private boolean dummyPending;

        EntryRange(Range source, long offset, long remaining, boolean dummyPending) {
            this.source = source;
            this.offset = offset;
            this.remaining = remaining;
            this.dummyPending = dummyPending;
        }

        @Override
        public int read() throws IOException {
            return read(oneByte, 0, 1) == -1 ? -1 : oneByte[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int start, int length) throws IOException {
            int count = (int) Math.min(length, remaining);
            if (count > 0) {
                source.read(offset, bytes, start, count);
                offset += count;
                remaining -= count;
            }
            if (count < length && remaining == 0 && dummyPending) {
                // Raw DEFLATE may require a dummy byte after the final compressed byte.
                bytes[start + count++] = 0;
                dummyPending = false;
            }
            return count == 0 && length != 0 ? -1 : count;
        }
    }

    private static final class CheckedInput extends InputStream {
        private final InputStream input;
        private final Entry entry;
        private final Inflater inflater;
        private final CRC32 crc = new CRC32();
        private final byte[] oneByte = new byte[1];
        private long read;
        private boolean complete;
        private boolean closed;

        CheckedInput(InputStream input, Entry entry, Inflater inflater) {
            this.input = input;
            this.entry = entry;
            this.inflater = inflater;
        }

        @Override
        public int read() throws IOException {
            return read(oneByte, 0, 1) == -1 ? -1 : oneByte[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int start, int length) throws IOException {
            if (start < 0 || length < 0 || start > bytes.length - length) {
                throw new IndexOutOfBoundsException();
            }
            if (closed) {
                throw new IOException("Поток записи ZIP закрыт.");
            }
            if (length == 0) {
                return 0;
            }
            if (complete) {
                return -1;
            }
            try {
                int count = input.read(bytes, start, length);
                if (count < 0) {
                    verifyEnd();
                    return -1;
                }
                if (count > entry.size - read) {
                    throw tooLarge();
                }
                crc.update(bytes, start, count);
                read += count;
                if (read == entry.size) {
                    if (input.read() != -1) {
                        throw tooLarge();
                    }
                    verifyEnd();
                }
                return count;
            } catch (IOException failed) {
                IOException error = failed instanceof ZipException
                        ? new IOException("Повреждена сжатая запись ZIP.", failed) : failed;
                try {
                    close();
                } catch (IOException cleanup) {
                    error.addSuppressed(cleanup);
                }
                throw error;
            }
        }

        private IOException tooLarge() {
            return new IOException("Размер распакованной книги превышает размер в оглавлении ZIP.");
        }

        private void verifyEnd() throws IOException {
            if (inflater != null
                    && (!inflater.finished() || inflater.getBytesRead() < entry.compressedSize)) {
                throw new IOException("Повреждена сжатая запись ZIP.");
            }
            if (read != entry.size || crc.getValue() != entry.crc) {
                throw new IOException("Размер или контрольная сумма книги не совпадает с оглавлением ZIP.");
            }
            complete = true;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                input.close();
            } finally {
                if (inflater != null) {
                    inflater.end();
                }
            }
        }
    }
}
