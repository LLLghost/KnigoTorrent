package ru.knigotor.core;

import com.frostwire.jlibtorrent.AddTorrentParams;
import com.frostwire.jlibtorrent.AlertListener;
import com.frostwire.jlibtorrent.FileStorage;
import com.frostwire.jlibtorrent.Priority;
import com.frostwire.jlibtorrent.SessionManager;
import com.frostwire.jlibtorrent.SessionParams;
import com.frostwire.jlibtorrent.SettingsPack;
import com.frostwire.jlibtorrent.StorageMode;
import com.frostwire.jlibtorrent.TorrentFlags;
import com.frostwire.jlibtorrent.TorrentHandle;
import com.frostwire.jlibtorrent.TorrentInfo;
import com.frostwire.jlibtorrent.TorrentStatus;
import com.frostwire.jlibtorrent.alerts.Alert;
import com.frostwire.jlibtorrent.alerts.AlertType;
import com.frostwire.jlibtorrent.alerts.PieceFinishedAlert;
import com.frostwire.jlibtorrent.swig.error_code;
import com.frostwire.jlibtorrent.swig.info_hash_t;
import com.frostwire.jlibtorrent.swig.settings_pack;
import com.frostwire.jlibtorrent.swig.sha1_hash;
import com.frostwire.jlibtorrent.swig.torrent_handle;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Reads verified, on-demand pieces from a BitTorrent v1 torrent. */
public final class TorrentReader implements AutoCloseable {
    private static final long STALL_TIMEOUT_SECONDS = 150;
    private static final long IO_TIMEOUT_SECONDS = 20;

    @FunctionalInterface
    public interface Progress {
        void update(long pieceIndex, int receivedBytes, int pieceBytes, int peers) throws IOException;
    }

    private final SessionManager session;
    private final TorrentHandle torrent;
    private final Progress progress;
    private final TorrentRanges.ReadBudget budget;
    private final File partFile;
    private final int pieceLength;
    private final int pieceCount;
    private final long totalLength;
    private final List<Padding> padding;
    private final Map<Integer, Long> pieceOffsets = new HashMap<>();

    private volatile CountDownLatch flushCompleted;
    private volatile PieceSignal expectedPiece;
    private RandomAccessFile data;
    private boolean started;
    private boolean closed;

    public TorrentReader(File metainfo, File storage, Progress progress) throws IOException {
        this(metainfo, storage, progress, new SettingsPack(), null);
    }

    TorrentReader(File metainfo, File storage, Progress progress, SettingsPack settings) throws IOException {
        this(metainfo, storage, progress, settings, null);
    }

    TorrentReader(File metainfo, File storage, Progress progress, TorrentRanges.ReadBudget budget) throws IOException {
        this(metainfo, storage, progress, new SettingsPack(), budget);
    }

    TorrentReader(File metainfo, File storage, Progress progress, SettingsPack settings, TorrentRanges.ReadBudget budget)
            throws IOException {
        checkInterrupted();
        if (budget != null) budget.check();
        if (!storage.isDirectory() && !storage.mkdirs()) {
            throw new IOException("Не удалось создать папку временной загрузки");
        }

        TorrentInfo info;
        try {
            info = new TorrentInfo(metainfo);
        } catch (IllegalArgumentException e) {
            throw new IOException("Не удалось прочитать метаданные торрента", e);
        }

        this.progress = progress;
        this.budget = budget;
        session = new SessionManager();
        try {
            info_hash_t hashes = info.infoHashType();
            if (!hashes.has_v1()) {
                throw new IOException("Требуется торрент с метаданными BitTorrent v1");
            }
            // libtorrent uses the truncated v2 hash as its storage name for hybrid torrents.
            sha1_hash hash = hashes.get_best();
            try {
                partFile = new File(storage, "." + hash.to_hex() + ".parts");
            } finally {
                hash.delete();
            }
            pieceLength = info.pieceLength();
            pieceCount = info.numPieces();
            totalLength = info.totalSize();
            padding = paddingRanges(info.files());

            settings.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false);
            settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
            settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
            settings.setInteger(settings_pack.int_types.stop_tracker_timeout.swigValue(), 2);
            SessionParams sessionParams = new SessionParams(settings);
            try {
                sessionParams.setPosixDiskIO();
                session.addListener(new AlertListener() {
                    @Override
                    public int[] types() {
                        return budget == null ? new int[] { AlertType.CACHE_FLUSHED.swig() }
                                : new int[] { AlertType.CACHE_FLUSHED.swig(), AlertType.PIECE_FINISHED.swig() };
                    }

                    @Override
                    public void alert(Alert<?> alert) {
                        if (alert instanceof PieceFinishedAlert) {
                            PieceSignal expected = expectedPiece;
                            if (expected != null && expected.index == ((PieceFinishedAlert) alert).pieceIndex()) {
                                expected.verified.countDown();
                            }
                            return;
                        }
                        CountDownLatch completed = flushCompleted;
                        if (completed != null) {
                            completed.countDown();
                        }
                    }
                });
                session.start(sessionParams);
            } finally {
                sessionParams.swig().delete();
            }

            AddTorrentParams params = new AddTorrentParams();
            error_code error = new error_code();
            try {
                params.torrentInfo(info);
                params.savePath(storage.getAbsolutePath());
                params.storageMode(StorageMode.STORAGE_MODE_SPARSE);
                params.filePriorities(Priority.array(Priority.IGNORE, info.numFiles()));
                params.piecePriorities(Priority.array(Priority.IGNORE, pieceCount));
                params.flags(params.flags().and_(TorrentFlags.AUTO_MANAGED.inv()).or_(TorrentFlags.PAUSED));
                torrent_handle handle = session.swig().add_torrent(params.swig(), error);
                if (error.value() != 0 || !handle.is_valid()) {
                    handle.delete();
                    throw new IOException("Не удалось открыть торрент: " + error.message());
                }
                torrent = new TorrentHandle(handle);
            } finally {
                error.delete();
                params.swig().delete();
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            stopSession();
            throw e;
        } finally {
            info.swig().delete();
        }
    }

    /** Reads exactly {@code length} bytes or throws. Offsets are relative to the entire torrent. */
    public synchronized void read(long absoluteOffset, byte[] to, int dstOffset, int length) throws IOException {
        if (closed) {
            throw new IOException("Загрузка закрыта");
        }
        if (dstOffset < 0 || length < 0 || dstOffset > to.length - length) {
            throw new IndexOutOfBoundsException("Неверный диапазон буфера");
        }
        if (absoluteOffset < 0 || absoluteOffset > totalLength - length) {
            throw new EOFException("Запрошен диапазон за границами торрента");
        }
        while (length > 0) {
            checkInterrupted();
            int piece = (int) (absoluteOffset / pieceLength);
            int withinPiece = (int) (absoluteOffset % pieceLength);
            int count = Math.min(length, pieceLength - withinPiece);
            readWithinPiece(piece, withinPiece, to, dstOffset, count);
            absoluteOffset += count;
            dstOffset += count;
            length -= count;
        }
    }

    synchronized void prioritize(long piece) throws IOException {
        checkInterrupted();
        if (closed || piece < 0 || piece >= pieceCount) throw new IOException("Неверный торрент-блок.");
        torrent.piecePriority((int) piece, Priority.NORMAL);
    }

    private void readWithinPiece(int piece, int start, byte[] to, int dstOffset, int length) throws IOException {
        long pieceStart = (long) piece * pieceLength;
        long cursor = pieceStart + start;
        long end = cursor + length;
        int padIndex = firstPaddingAfter(cursor);
        long diskOffset = -1;
        while (cursor < end) {
            Padding pad = padIndex < padding.size() ? padding.get(padIndex) : null;
            if (pad != null && cursor >= pad.start) {
                if (diskOffset < 0 && !pieceOffsets.containsKey(piece)) {
                    waitForPiece(piece, pieceSize(piece));
                }
                int count = (int) (Math.min(end, pad.end) - cursor);
                Arrays.fill(to, dstOffset, dstOffset + count, (byte) 0);
                dstOffset += count;
                cursor += count;
                padIndex++;
            } else {
                if (diskOffset < 0) diskOffset = pieceOffset(piece);
                int count = (int) ((pad == null ? end : Math.min(end, pad.start)) - cursor);
                data.seek(diskOffset + cursor - pieceStart);
                data.readFully(to, dstOffset, count);
                dstOffset += count;
                cursor += count;
            }
        }
    }

    private int firstPaddingAfter(long offset) {
        int low = 0;
        int high = padding.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (padding.get(middle).end <= offset) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    private static List<Padding> paddingRanges(FileStorage files) {
        List<Padding> result = new ArrayList<>();
        int count = files.numFiles();
        for (int file = 0; file < count; file++) {
            if (files.padFileAt(file) && files.fileSize(file) > 0) {
                long start = files.fileOffset(file);
                result.add(new Padding(start, start + files.fileSize(file)));
            }
        }
        return result;
    }

    private static final class Padding {
        final long start;
        final long end;

        Padding(long start, long end) {
            this.start = start;
            this.end = end;
        }
    }

    private int pieceSize(int piece) {
        return (int) Math.min(pieceLength, totalLength - (long) piece * pieceLength);
    }

    private long pieceOffset(int piece) throws IOException {
        Long cached = pieceOffsets.get(piece);
        if (cached != null) {
            return cached;
        }

        waitForPiece(piece, pieceSize(piece));
        flushCache();

        // The pinned libtorrent release stores every skipped file in .parts. Its big-endian
        // header contains the piece count, piece length and piece-to-slot table, padded to 1 KiB.
        if (data == null) {
            data = new RandomAccessFile(partFile, "r");
        }
        data.seek(0);
        if (data.readInt() != pieceCount || data.readInt() != pieceLength) {
            throw new IOException("Повреждён заголовок временного хранилища торрента");
        }
        data.seek((2L + piece) * Integer.BYTES);
        int slot = data.readInt();
        long headerLength = ((2L + pieceCount) * Integer.BYTES + 1023) & ~1023L;
        long offset = headerLength + (long) slot * pieceLength;
        // libtorrent stores real data only. Logical trailing pad bytes can extend past EOF.
        if (slot < 0 || slot >= pieceCount || offset >= data.length()) {
            throw new IOException("Запрошенный кусок отсутствует во временном хранилище");
        }
        pieceOffsets.put(piece, offset);
        return offset;
    }

    private void waitForPiece(int piece, int pieceSize) throws IOException {
        PieceSignal signal = budget == null ? null : new PieceSignal(piece);
        expectedPiece = signal;
        try {
            waitForVerifiedPiece(piece, pieceSize, signal);
        } finally {
            expectedPiece = null;
        }
    }

    private void waitForVerifiedPiece(int piece, int pieceSize, PieceSignal signal) throws IOException {
        if (budget != null) budget.check();
        TorrentStatus initial = torrent.status(true);
        long previouslyDownloaded;
        try {
            previouslyDownloaded = initial.totalPayloadDownload();
        } finally {
            initial.swig().delete();
        }

        torrent.piecePriority(piece, Priority.NORMAL);
        if (!started) {
            // The native session can start paused independently of the torrent handle.
            session.resume();
            torrent.resume();
            started = true;
        }

        int lastReceived = -1;
        int peers = 0;
        long lastProgress = System.nanoTime();
        while (!torrent.havePiece(piece)) {
            checkInterrupted();
            TorrentStatus status = torrent.status(true);
            try {
                if (status.errorCode().isError()) {
                    throw new IOException("Ошибка торрента: " + status.errorCode().message());
                }
                int received = (int) Math.min(pieceSize, Math.max(0L,
                        status.totalPayloadDownload() - previouslyDownloaded));
                peers = status.numPeers();
                if (received > lastReceived) {
                    lastReceived = received;
                    lastProgress = System.nanoTime();
                }
                reportProgress(piece, received, pieceSize, peers);
            } finally {
                status.swig().delete();
            }
            if (System.nanoTime() - lastProgress >= TimeUnit.SECONDS.toNanos(STALL_TIMEOUT_SECONDS)) {
                throw new IOException("Загрузка остановилась: нет пиров с нужным куском или данные не поступают");
            }
            try {
                if (signal == null) {
                    Thread.sleep(250);
                } else {
                    long timeout = Math.min(budget.remainingNanos(), TimeUnit.MILLISECONDS.toNanos(250));
                    if (signal.verified.getCount() == 0) TimeUnit.NANOSECONDS.sleep(timeout);
                    else signal.verified.await(timeout, TimeUnit.NANOSECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Загрузка отменена");
            }
        }
        reportProgress(piece, pieceSize, pieceSize, peers);
    }

    private static final class PieceSignal {
        final int index;
        final CountDownLatch verified = new CountDownLatch(1);

        PieceSignal(int index) { this.index = index; }
    }

    private void reportProgress(int piece, int received, int pieceSize, int peers) throws IOException {
        if (progress != null) {
            progress.update(piece, received, pieceSize, peers);
        }
    }

    private void flushCache() throws IOException {
        checkInterrupted();
        CountDownLatch complete = new CountDownLatch(1);
        flushCompleted = complete;
        try {
            long timeout = TimeUnit.SECONDS.toNanos(IO_TIMEOUT_SECONDS);
            if (budget != null) timeout = Math.min(timeout, budget.remainingNanos());
            torrent.flushCache();
            if (!complete.await(timeout, TimeUnit.NANOSECONDS)) {
                if (budget != null) budget.check();
                throw new IOException("Торрент-клиент не успел сохранить скачанный кусок");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Загрузка отменена");
        } finally {
            flushCompleted = null;
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Загрузка отменена");
        }
    }

    private void stopSession() {
        boolean interrupted = Thread.interrupted();
        try {
            session.stop();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (data != null) {
                data.close();
            }
        } finally {
            stopSession();
            torrent.swig().delete();
        }
    }
}
