package ru.knigotor;

import android.app.Application;
import android.content.Intent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import ru.knigotor.core.TorrentCollectionImport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class IndexingServiceTest {
    @Config(sdk = 30)
    @Test public void userIntakeStartsForegroundFromVisibleAppAndSurvivesLeavingIt() {
        Application application = RuntimeEnvironment.getApplication();
        AutomaticIndex index = AutomaticIndex.get(application);
        index.beginIntake();
        try {
            // Queuing while hidden must never try to start a foreground service.
            assertNull(shadowOf(application).getNextStartedService());
            index.activityStarted(application);
            Intent request = shadowOf(application).getNextStartedService();
            assertNotNull(request);
            assertEquals(IndexingService.class.getName(), request.getComponent().getClassName());

            ServiceController<IndexingService> controller =
                    Robolectric.buildService(IndexingService.class, request).create();
            IndexingService service = controller.get();
            try {
                assertEquals(IndexingService.START_STICKY, service.onStartCommand(request, 0, 1));
                assertNotNull(shadowOf(service).getLastForegroundNotification());
                index.activityStopped(application);
                assertNotNull(shadowOf(service).getLastForegroundNotification());
            } finally {
                controller.destroy();
            }
        } finally {
            index.activityStopped(application);
            index.endIntake();
        }
    }
    @Test public void importsQueuedCatalogWithTheActivityAlreadyStopped() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        SourceRegistry registry = SourceRegistry.get(app);
        AutomaticIndex index = AutomaticIndex.get(app);
        File torrent = File.createTempFile("synthetic-", ".torrent", app.getCacheDir());
        // A pure metadata fixture, no real file, peer, tracker, or connection.
        Files.write(torrent.toPath(), ("d4:infod6:lengthi1e4:name11:fixture.zip"
                + "12:piece lengthi16384e6:pieces20:00000000000000000000ee")
                .getBytes(StandardCharsets.US_ASCII));
        SourceRegistry.Source source = registry.addBundle(
                TorrentCollectionImport.discover(torrent, new File(app.getFilesDir(), "torrent")), null).get(0);

        File input = File.createTempFile("inpx-", ".inpx", app.getCacheDir());
        String row = String.join("\u0004", "Fixture,Test,", "sf", "Background fixture", "", "",
                "fictional", "1", "1", "0", "fb2", "2026-01-01", "en", "", "");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(input.toPath()))) {
            zip.putNextEntry(new ZipEntry("fixture.inp"));
            zip.write((row + "\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        index.activityStarted(app);
        index.beginIntake();
        Intent request = shadowOf(app).getNextStartedService();
        assertNotNull(request);
        ServiceController<IndexingService> controller = Robolectric.buildService(IndexingService.class, request).create();
        try {
            assertEquals(IndexingService.START_STICKY, controller.get().onStartCommand(request, 0, 1));
            index.activityStopped(app);
            index.enqueueLocalIndex(source, input);
            assertTrue(input.delete());
            index.endIntake();

            String key = ru.knigotor.core.TorrentMeta.load(torrent).key;
            CatalogDb db = CatalogStores.open(app, key);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (db.count(key) == 0 && System.nanoTime() < deadline) Thread.sleep(25);
            assertEquals("Index status: " + index.status(source.id) + ", key: " + CatalogStores.indexedKey(app, source), 1L, db.count(key));
            assertEquals("Background fixture", db.search(key, "background", 3, 0).get(0).title);
        } finally {
            index.activityStopped(app);
            index.endIntake();
            controller.destroy();
        }
    }

}
