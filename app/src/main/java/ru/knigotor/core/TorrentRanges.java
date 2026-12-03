package ru.knigotor.core;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class TorrentRanges implements AutoCloseable {
    private static final long MAX_CACHE = 192L * 1024 * 1024;
    private static final int SMALL_PIECE_LIMIT = 256 * 1024;
    private static final int STREAM_WINDOW = 16;

    private final File metainfo;
    private final TorrentMeta meta;
    private final File cache;
    private final File readOnlyCache;
    private final File scratch;
    private final TorrentReader.Progress progress;
    private final boolean allowNetwork;
    private final ReadBudget budget;
    private final Set<Long> requested;
    private TorrentReader reader;

    /** An optional shared limit for small, cancelable metadata reads. */
    public static final class ReadBudget {
        private final long started = System.nanoTime();
        private final long totalNanos;
        private final long idleNanos;
        private long remainingBytes;

        public ReadBudget(long maxNetworkBytes, long totalMillis, long idleMillis) {
            if (maxNetworkBytes < 0 || totalMillis <= 0 || idleMillis <= 0) {
                throw new IllegalArgumentException("Некорректные лимиты чтения описания.");
            }
            remainingBytes = maxNetworkBytes;
            totalNanos = TimeUnit.MILLISECONDS.toNanos(totalMillis);
            idleNanos = TimeUnit.MILLISECONDS.toNanos(idleMillis);
        }

        public void check() throws IOException {
            remainingNanos();
        }

        long remainingNanos() throws IOException {
            checkInterrupted();
            long left = totalNanos - (System.nanoTime() - started);
            if (left <= 0) throw new ReadBudgetException("Истекло время ожидания описания из раздачи.");
            return left;
        }

        private synchronized void reserve(long bytes) throws IOException {
            check();
            if (remainingBytes < bytes) {
                throw new ReadBudgetException("Для чтения описания требуется больше блоков раздачи.");
            }
            remainingBytes -= bytes;
        }

        private TorrentReader.Progress monitor(TorrentReader.Progress callback) {
            return new TorrentReader.Progress() {
                private long lastByte;
                private long previousPiece = -1;
                private int previousBytes;

                @Override public void update(long piece, int bytes, int total, int peers) throws IOException {
                    check();
                    long now = System.nanoTime();
                    if (piece != previousPiece) {
                        previousPiece = piece;
                        previousBytes = 0;
                        lastByte = now;
                    }
                    if (bytes > previousBytes) {
                        previousBytes = bytes;
                        lastByte = now;
                    } else if (now - lastByte >= idleNanos) {
                        throw new ReadBudgetException("Раздача пока не передаёт блоки описания.");
                    }
                    if (callback != null) callback.update(piece, bytes, total, peers);
                }
            };
        }
    }

    public static final class ReadBudgetException extends IOException {
        private static final long serialVersionUID = 1L;

        private ReadBudgetException(String message) { super(message); }
    }

    public TorrentRanges(File metainfo, TorrentMeta meta, File cache, File scratch,
                         TorrentReader.Progress progress) throws IOException {
        this(metainfo, meta, cache, scratch, progress, true);
    }

    public TorrentRanges(File metainfo, TorrentMeta meta, File cache, File scratch,
                         TorrentReader.Progress progress, boolean allowNetwork) throws IOException {
        this(metainfo, meta, cache, scratch, progress, allowNetwork, null);
    }

    public TorrentRanges(File metainfo, TorrentMeta meta, File cache, File scratch,
                         TorrentReader.Progress progress, boolean allowNetwork, File readOnlyCache) throws IOException {
        this(metainfo, meta, cache, scratch, progress, allowNetwork, readOnlyCache, null);
    }

    public TorrentRanges(File metainfo, TorrentMeta meta, File cache, File scratch,
                         TorrentReader.Progress progress, boolean allowNetwork, File readOnlyCache, ReadBudget budget)
            throws IOException {
        this.metainfo = metainfo;
        this.meta = meta;
        this.cache = cache;
        this.readOnlyCache = readOnlyCache;
        this.scratch = scratch;
        this.progress = budget == null ? progress : budget.monitor(progress);
        this.allowNetwork = allowNetwork;
        this.budget = budget;
        requested = budget == null ? null : new HashSet<>();
        if (!cache.isDirectory() && !cache.mkdirs()) {
            throw new IOException("Не удалось открыть кэш торрент-блоков.");
        }
    }

    public void copy(TorrentMeta.Entry entry, OutputStream output) throws IOException {
        byte[] buffer = new byte[256 * 1024];
        boolean stream = allowNetwork && budget == null
                && meta.pieceSize <= SMALL_PIECE_LIMIT && entry.size > meta.pieceSize;
        long last = (entry.offset + entry.size - 1) / meta.pieceSize;
        long queuedThrough = -1;
        for (long offset = 0; offset < entry.size; ) {
            long first = (entry.offset + offset) / meta.pieceSize;
            if (stream && first > queuedThrough) {
                queuedThrough = Math.min(last, first + STREAM_WINDOW - 1);
                for (long piece = first; piece <= queuedThrough; piece++) {
                    if (!hasPiece(cache, meta, piece) && !hasPiece(readOnlyCache, meta, piece)) {
                        openReader().prioritize(piece);
                    }
                }
            }
            long available = entry.size - offset;
            if (stream && queuedThrough < last) {
                available = Math.min(available, (queuedThrough + 1) * meta.pieceSize - entry.offset - offset);
            }
            int length = (int) Math.min(buffer.length, available);
            read(entry.offset + offset, buffer, 0, length);
            output.write(buffer, 0, length);
            offset += length;
        }
    }

    public void read(long offset, byte[] to, int start, int length) throws IOException {
        if (offset < 0 || length < 0 || offset > meta.totalBytes - length
                || start < 0 || start > to.length - length) {
            throw new IOException("Диапазон выходит за пределы раздачи.");
        }
        while (length > 0) {
            checkInterrupted();
            long piece = offset / meta.pieceSize;
            int pieceOffset = (int) (offset % meta.pieceSize);
            int count = Math.min(length, meta.pieceSize - pieceOffset);
            if (budget != null) budget.check();
            File saved = cachedPiece(piece);
            if (saved != null) {
                try (RandomAccessFile input = new RandomAccessFile(saved, "r")) {
                    input.seek(pieceOffset);
                    input.readFully(to, start, count);
                } catch (IOException vanished) {
                    if (saved.isFile() || !allowNetwork) throw vanished;
                    readUncached(piece, offset, pieceOffset, to, start, count);
                }
            } else {
                readUncached(piece, offset, pieceOffset, to, start, count);
            }
            offset += count;
            start += count;
            length -= count;
        }
    }

    private void readUncached(long piece, long offset, int pieceOffset, byte[] to, int start, int count)
            throws IOException {
        if (!allowNetwork) {
            throw new IOException(budget == null ? "Кэш каталога очищен. Обнови порядок серий через меню «Ещё»."
                    : "Нужного блока нет в кэше.");
        }
        if (budget != null) {
            // libtorrent checks the entire piece before returning this range. Keeping the verified
            // piece in the operation's .parts avoids an extra 16–32 MiB heap copy and cache eviction.
            if (!requested.contains(piece)) {
                budget.reserve(pieceSize(meta, piece));
                requested.add(piece);
            }
            openReader().read(offset, to, start, count);
            return;
        }
        try (RandomAccessFile input = new RandomAccessFile(fetchPiece(piece), "r")) {
            input.seek(pieceOffset);
            input.readFully(to, start, count);
        }
    }

    public static boolean isCached(File cache, TorrentMeta meta, TorrentMeta.Entry entry) {
        return isCached(cache, null, meta, entry);
    }

    public static boolean isCached(File cache, File readOnlyCache, TorrentMeta meta, TorrentMeta.Entry entry) {
        if (entry == null || entry.size <= 0) return false;
        long first = entry.offset / meta.pieceSize;
        long last = (entry.offset + entry.size - 1) / meta.pieceSize;
        for (long piece = first; piece <= last; piece++) {
            if (!hasPiece(cache, meta, piece) && !hasPiece(readOnlyCache, meta, piece)) return false;
        }
        return true;
    }

    private static boolean hasPiece(File cache, TorrentMeta meta, long piece) {
        if (cache == null) return false;
        File file = cachedFile(cache, meta, piece);
        return file.isFile() && file.length() == pieceSize(meta, piece);
    }

    private static File cachedFile(File cache, TorrentMeta meta, long piece) {
        return new File(cache, meta.key + "-" + piece + ".piece");
    }

    private static int pieceSize(TorrentMeta meta, long piece) {
        return (int) Math.min(meta.pieceSize, meta.totalBytes - piece * meta.pieceSize);
    }

    private File cachedPiece(long piece) {
        File file = cachedFile(cache, meta, piece);
        int size = pieceSize(meta, piece);
        if (file.isFile() && file.length() == size) {
            if (System.currentTimeMillis() - file.lastModified() > 10_000L) {
                file.setLastModified(System.currentTimeMillis());
            }
            return file;
        }
        if (hasPiece(readOnlyCache, meta, piece)) return cachedFile(readOnlyCache, meta, piece);
        return null;
    }

    private File fetchPiece(long piece) throws IOException {
        File file = cachedFile(cache, meta, piece);
        long offset = piece * meta.pieceSize;
        int size = pieceSize(meta, piece);
        evict(size);
        byte[] data = new byte[size];
        openReader().read(offset, data, 0, size);
        checkInterrupted();
        File temporary = File.createTempFile("block-", ".tmp", cache);
        try {
            Files.write(temporary.toPath(), data);
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } finally {
            temporary.delete();
        }
        return file;
    }

    private TorrentReader openReader() throws IOException {
        if (reader == null) {
            if (budget == null) reader = new TorrentReader(metainfo, scratch, progress);
            else reader = new TorrentReader(metainfo, scratch, progress, budget);
        }
        return reader;
    }

    private void evict(int required) {
        File[] existing = cache.listFiles();
        if (existing == null) return;
        long size = 0;
        for (File file : existing) size += file.length();
        if (size + required <= MAX_CACHE) return;
        Arrays.sort(existing, Comparator.comparingLong(File::lastModified));
        for (File file : existing) {
            long length = file.length();
            if (file.delete()) size -= length;
            if (size + required <= MAX_CACHE) return;
        }
    }

    public static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Операция отменена.");
        }
    }

    @Override
    public void close() throws IOException {
        if (reader != null) reader.close();
    }
}
