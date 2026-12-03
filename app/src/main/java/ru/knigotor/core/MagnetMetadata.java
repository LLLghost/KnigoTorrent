package ru.knigotor.core;

import com.frostwire.jlibtorrent.AlertListener;
import com.frostwire.jlibtorrent.SessionManager;
import com.frostwire.jlibtorrent.SessionParams;
import com.frostwire.jlibtorrent.SettingsPack;
import com.frostwire.jlibtorrent.TorrentFlags;
import com.frostwire.jlibtorrent.TorrentHandle;
import com.frostwire.jlibtorrent.Vectors;
import com.frostwire.jlibtorrent.alerts.Alert;
import com.frostwire.jlibtorrent.alerts.AlertType;
import com.frostwire.jlibtorrent.alerts.SaveResumeDataAlert;
import com.frostwire.jlibtorrent.alerts.TorrentAlert;
import com.frostwire.jlibtorrent.swig.add_torrent_params;
import com.frostwire.jlibtorrent.swig.byte_vector;
import com.frostwire.jlibtorrent.swig.entry;
import com.frostwire.jlibtorrent.swig.error_code;
import com.frostwire.jlibtorrent.swig.info_hash_t;
import com.frostwire.jlibtorrent.swig.int_vector;
import com.frostwire.jlibtorrent.swig.libtorrent;
import com.frostwire.jlibtorrent.swig.settings_pack;
import com.frostwire.jlibtorrent.swig.sha1_hash;
import com.frostwire.jlibtorrent.swig.sha256_hash_vector_vector;
import com.frostwire.jlibtorrent.swig.string_vector;
import com.frostwire.jlibtorrent.swig.torrent_handle;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Resolves BEP 9 metadata in an isolated session that cannot request torrent contents. */
public final class MagnetMetadata {
    private static final int MAX_MAGNET_LENGTH = 256 * 1024;
    private static final int TIMEOUT_SECONDS = 120;

    private MagnetMetadata() {
    }

    public static void resolve(String magnet, File dest) throws IOException {
        resolve(magnet, dest, TIMEOUT_SECONDS);
    }

    public static void resolve(String magnet, File dest, int timeoutSeconds) throws IOException {
        SettingsPack settings = new SettingsPack();
        try {
            resolve(magnet, dest, settings, timeoutSeconds);
        } finally {
            settings.swig().delete();
        }
    }

    static void resolve(String magnet, File dest, SettingsPack settings) throws IOException {
        resolve(magnet, dest, settings, TIMEOUT_SECONDS);
    }

    private static void resolve(String magnet, File dest, SettingsPack settings, int timeoutSeconds) throws IOException {
        checkInterrupted();
        if (timeoutSeconds <= 0) throw new IllegalArgumentException("Таймаут должен быть положительным.");
        if (magnet == null || magnet.length() > MAX_MAGNET_LENGTH
                || !magnet.trim().regionMatches(true, 0, "magnet:?", 0, 8)) {
            throw new IOException("Нужна корректная magnet-ссылка.");
        }
        error_code error = new error_code();
        add_torrent_params params = null;
        try {
            params = add_torrent_params.parse_magnet_uri(magnet.trim(), error);
            if (params == null || error.value() != 0) {
                throw new IOException("В magnet-ссылке нет корректного идентификатора раздачи.");
            }
            info_hash_t hashes = params.getInfo_hashes();
            if (hashes == null || !hashes.has_v1()) {
                throw new IOException("Для импорта magnet нужен идентификатор BitTorrent v1 (btih).");
            }
            sha1_hash v1 = hashes.getV1();
            String expected;
            try {
                expected = v1.to_hex();
            } finally {
                v1.delete();
            }

            Path target = dest.toPath().toAbsolutePath();
            Path parent = target.getParent();
            if (parent == null) throw new IOException("Недоступна папка для метаданных торрента.");
            Path storage = Files.createTempDirectory(parent, ".magnet-work-");
            byte[] bytes;
            try {
                bytes = fetch(params, storage, settings, timeoutSeconds);
                if (!expected.equals(TorrentMeta.parse(bytes).key)) {
                    throw new IOException("Хэш полученных метаданных отличается от magnet-ссылки.");
                }
            } finally {
                removeTree(storage);
            }
            checkInterrupted();

            Path staging = Files.createTempFile(parent, ".magnet-", ".tmp");
            try {
                Files.write(staging, bytes);
                checkInterrupted();
                try {
                    Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(staging);
            }
        } finally {
            if (params != null) params.delete();
            error.delete();
        }
    }

    private static byte[] fetch(add_torrent_params params, Path storage, SettingsPack settings, int timeoutSeconds)
            throws IOException {
        string_vector trackers = params.get_trackers();
        int_vector tiers = params.get_tracker_tiers();
        string_vector webSeeds = params.get_url_seeds();
        MetadataAlerts alerts = new MetadataAlerts(trackers, tiers, webSeeds);
        SessionManager session = new SessionManager();
        torrent_handle torrent = null;
        try {
            settings.setMaxMetadataSize(TorrentMeta.MAX_META_BYTES);
            settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
            settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
            settings.setInteger(settings_pack.int_types.stop_tracker_timeout.swigValue(), 2);
            SessionParams sessionParams = new SessionParams(settings);
            try {
                sessionParams.setPosixDiskIO();
                session.addListener(alerts);
                session.start(sessionParams);
            } finally {
                sessionParams.swig().delete();
            }

            params.setSave_path(storage.toString());
            params.setFlags(params.getFlags().and_(TorrentFlags.AUTO_MANAGED.inv())
                    .or_(TorrentFlags.PAUSED).or_(TorrentFlags.UPLOAD_MODE)
                    .or_(TorrentFlags.STOP_WHEN_READY).or_(libtorrent.getDefault_dont_download()));
            error_code error = new error_code();
            try {
                torrent = session.swig().add_torrent(params, error);
                if (error.value() != 0 || torrent == null || !torrent.is_valid()) {
                    throw new IOException("Торрент-движок не принял magnet-ссылку.");
                }
            } finally {
                error.delete();
            }
            checkInterrupted();
            session.resume();
            torrent.resume();
            try {
                if (!alerts.ready.await(timeoutSeconds, TimeUnit.SECONDS)) {
                    throw new IOException("Не удалось получить метаданные magnet. Проверь подключение и наличие пиров.");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Получение метаданных magnet отменено.");
            }
            checkInterrupted();
            if (alerts.failure != null) throw alerts.failure;
            return alerts.bytes;
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                session.stop();
            } finally {
                if (torrent != null) torrent.delete();
                trackers.delete();
                tiers.delete();
                webSeeds.delete();
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private static final class MetadataAlerts implements AlertListener {
        final CountDownLatch ready = new CountDownLatch(1);
        final string_vector trackers;
        final int_vector tiers;
        final string_vector webSeeds;
        byte[] bytes;
        IOException failure;

        MetadataAlerts(string_vector trackers, int_vector tiers, string_vector webSeeds) {
            this.trackers = trackers;
            this.tiers = tiers;
            this.webSeeds = webSeeds;
        }

        @Override public int[] types() {
            return new int[] { AlertType.METADATA_RECEIVED.swig(), AlertType.SAVE_RESUME_DATA.swig(),
                    AlertType.SAVE_RESUME_DATA_FAILED.swig(), AlertType.TORRENT_ERROR.swig() };
        }

        @Override public void alert(Alert<?> event) {
            if (ready.getCount() == 0) return;
            try {
                if (event.type() == AlertType.METADATA_RECEIVED) {
                    TorrentHandle handle = ((TorrentAlert<?>) event).handle();
                    handle.pause();
                    handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
                    return;
                }
                if (!(event instanceof SaveResumeDataAlert)) {
                    throw new IOException("Торрент-движок не смог получить метаданные magnet.");
                }
                add_torrent_params metadata = ((SaveResumeDataAlert) event).params().swig();
                metadata.set_trackers(trackers);
                metadata.set_tracker_tiers(tiers);
                metadata.set_url_seeds(webSeeds);
                // BEP 9 supplies the exact info dictionary; hybrid v1 downloads can use its SHA-1 pieces.
                sha256_hash_vector_vector noLayers = new sha256_hash_vector_vector();
                try {
                    metadata.set_merkle_trees(noLayers);
                    entry torrent = libtorrent.write_torrent_file(metadata, libtorrent.getAllow_missing_piece_layer());
                    try {
                        byte_vector encoded = torrent.bencode();
                        try {
                            if (encoded.size() <= 0 || encoded.size() > TorrentMeta.MAX_META_BYTES) {
                                throw new IOException("Размер метаданных magnet превышает лимит.");
                            }
                            bytes = Vectors.byte_vector2bytes(encoded);
                        } finally {
                            encoded.delete();
                        }
                    } finally {
                        torrent.delete();
                    }
                } finally {
                    noLayers.delete();
                }
            } catch (IOException known) {
                failure = known;
            } catch (RuntimeException invalid) {
                failure = new IOException("Торрент-движок вернул некорректные метаданные magnet.");
            }
            ready.countDown();
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Получение метаданных magnet отменено.");
        }
    }

    private static void removeTree(Path path) throws IOException {
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
