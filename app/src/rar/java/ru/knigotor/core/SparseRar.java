package ru.knigotor.core;

import com.github.junrar.Archive;
import com.github.junrar.exception.RarException;
import com.github.junrar.io.SeekableReadOnlyByteChannel;
import com.github.junrar.rarfile.FileHeader;
import com.github.junrar.volume.Volume;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.Locale;

/** Single-volume RAR4 extraction over a random-access input without a temporary archive. */
public final class SparseRar {
    private static final int MAX_HEADER_BYTES = 48 * 1024 * 1024;

    private SparseRar() {
    }

    public static boolean isSupported() {
        return true;
    }

    /** Lets an overlaid library try the older archive only after a confirmed miss. */
    public static final class EntryNotFoundException extends IOException {
        EntryNotFoundException() {
            super("Книга не найдена в архиве RAR.");
        }
    }

    public static void extract(SparseZip.Range source, long archiveSize, String entryName, OutputStream output)
            throws IOException {
        String wanted = normalized(entryName);
        if (wanted.isEmpty() || archiveSize < 8) {
            throw new IOException("Некорректное имя книги или заголовок архива RAR.");
        }
        requireRar4(source);

        RangeChannel channel = new RangeChannel(source, archiveSize);
        try (Archive archive = new Archive((owner, previous) -> {
            if (previous != null) throw new IOException("Многотомные архивы RAR не поддерживаются.");
            return new Volume() {
                @Override
                public SeekableReadOnlyByteChannel getChannel() {
                    return channel;
                }

                @Override
                public long getLength() {
                    return archiveSize;
                }

                @Override
                public Archive getArchive() {
                    return owner;
                }
            };
        }, null, null)) {
            if (archive.isEncrypted()) throw new IOException("Архив RAR зашифрован.");
            if (archive.getMainHeader() == null) throw new IOException("Не найден заголовок RAR.");
            if (archive.getMainHeader().isMultiVolume()) {
                throw new IOException("Многотомные архивы RAR не поддерживаются.");
            }

            FileHeader selected = null;
            int bestRank = 0;
            boolean ambiguous = false;
            for (FileHeader header : archive.getFileHeaders()) {
                if (header.isDirectory()) continue;
                int rank = matchRank(header, wanted);
                if (rank > bestRank) {
                    selected = header;
                    bestRank = rank;
                    ambiguous = false;
                } else if (rank > 0 && rank == bestRank) {
                    ambiguous = true;
                }
            }
            if (selected == null) throw new EntryNotFoundException();
            if (ambiguous) throw new IOException("В архиве RAR найдено несколько записей с таким именем.");
            if (selected.isEncrypted()) throw new IOException("Запись RAR зашифрована.");
            if (selected.isSplitBefore() || selected.isSplitAfter()) {
                throw new IOException("Запись RAR распределена по нескольким томам.");
            }

            channel.headerScan = false;
            CheckedOutput checked = new CheckedOutput(output, selected.getFullUnpackSize());
            archive.extractFile(selected, checked);
            if (checked.remaining != 0) throw new EOFException("Не прочитаны все данные книги из RAR.");
        } catch (RarException failure) {
            for (Throwable cause = failure.getCause(); cause != null && cause != failure; cause = cause.getCause()) {
                if (cause instanceof IOException) throw (IOException) cause;
            }
            throw new IOException("Не удалось распаковать книгу из RAR.", failure);
        }
    }

    private static void requireRar4(SparseZip.Range source) throws IOException {
        byte[] signature = new byte[8];
        source.read(0, signature, 0, signature.length);
        if (signature[0] != 'R' || signature[1] != 'a' || signature[2] != 'r' || signature[3] != '!'
                || signature[4] != 0x1a || signature[5] != 7) {
            throw new IOException("Формат архива RAR не распознан.");
        }
        if (signature[6] == 1 && signature[7] == 0) {
            throw new IOException("Для этого архива нужна поддержка RAR5. Сейчас доступен RAR4.");
        }
        if (signature[6] != 0) throw new IOException("Версия архива RAR не поддерживается.");
    }

    private static int matchRank(FileHeader header, String wanted) {
        int rank = matchRank(normalized(header.getFileName()), wanted);
        if (rank != 3 && !header.isUnicode()) {
            byte[] bytes = header.getFileNameByteArray();
            if (bytes != null && bytes.length != 0) {
                rank = Math.max(rank, legacyRank(bytes, "IBM866", wanted));
                rank = Math.max(rank, legacyRank(bytes, "windows-1251", wanted));
                rank = Math.max(rank, legacyRank(bytes, "IBM437", wanted));
            }
        }
        return rank;
    }

    private static int legacyRank(byte[] bytes, String encoding, String wanted) {
        return Charset.isSupported(encoding)
                ? matchRank(normalized(new String(bytes, Charset.forName(encoding))), wanted) : 0;
    }

    private static String normalized(String path) {
        return path == null ? "" : path.replace('\\', '/');
    }

    private static int matchRank(String name, String wanted) {
        if (name.equals(wanted)) return 3;
        if (name.equalsIgnoreCase(wanted)) return 2;
        String basename = name.substring(name.lastIndexOf('/') + 1);
        String wantedName = wanted.substring(wanted.lastIndexOf('/') + 1);
        return basename.toLowerCase(Locale.ROOT).equals(wantedName.toLowerCase(Locale.ROOT)) ? 1 : 0;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Операция отменена.");
    }

    private static final class RangeChannel implements SeekableReadOnlyByteChannel {
        private final SparseZip.Range source;
        private final long length;
        private final byte[] single = new byte[1];
        private long position;
        private long headersRead;
        private boolean headerScan = true;

        RangeChannel(SparseZip.Range source, long length) {
            this.source = source;
            this.length = length;
        }

        @Override
        public long getPosition() {
            return position;
        }

        @Override
        public void setPosition(long position) throws IOException {
            checkInterrupted();
            if (position < 0 || position > length) throw new EOFException("Выход за границы RAR.");
            this.position = position;
        }

        @Override
        public int read() throws IOException {
            return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
        }

        @Override
        public int read(byte[] dest, int offset, int length) throws IOException {
            checkInterrupted();
            if (offset < 0 || length < 0 || offset > dest.length - length) {
                throw new IndexOutOfBoundsException("Некорректная граница буфера RAR.");
            }
            if (length == 0) return 0;
            if (position == this.length) return -1;
            int amount = (int) Math.min(length, this.length - position);
            if (headerScan) {
                headersRead += amount;
                if (headersRead > MAX_HEADER_BYTES) throw new IOException("Слишком большой каталог RAR.");
            }
            source.read(position, dest, offset, amount);
            position += amount;
            return amount;
        }

        @Override
        public int readFully(byte[] bytes, int length) throws IOException {
            int actual = read(bytes, 0, length);
            if (actual >= 0 && actual < length) throw new EOFException("Обрезан заголовок RAR.");
            return actual;
        }

        @Override
        public void close() {
            // The caller owns the range provider.
        }
    }

    private static final class CheckedOutput extends OutputStream {
        private final OutputStream output;
        private long remaining;

        CheckedOutput(OutputStream output, long size) throws IOException {
            if (size < 0) throw new IOException("Некорректный размер книги в RAR.");
            this.output = output;
            remaining = size;
        }

        @Override
        public void write(int value) throws IOException {
            reserve(1);
            output.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            reserve(length);
            output.write(bytes, offset, length);
        }

        private void reserve(int length) throws IOException {
            checkInterrupted();
            if (length > remaining) throw new IOException("Размер книги больше, чем указано в архиве RAR.");
            remaining -= length;
        }
    }
}
