package ru.knigotor;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import ru.knigotor.core.Inpx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class OfflineRatingsResponsivenessTest {
    @Test public void readersCanSeePreviousRatingsWhileNewImportIsWriting() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        OpenLibraryRatings data = OpenLibraryRatings.get(app);
        data.install(pack("2026-11-30", 1), count -> {});
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch importing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try {
            Future<OpenLibraryRatings.Snapshot> install = workers.submit(() ->
                    data.install(pack("2026-12-31", 4096), count -> {
                        importing.countDown();
                        try {
                            if (!finish.await(15, TimeUnit.SECONDS)) throw new AssertionError("test waited");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }));
            assertTrue("writer entered import transaction", importing.await(12, TimeUnit.SECONDS));
            Future<String> read = workers.submit(() -> data.current().date);
            assertEquals("2026-11-30", read.get(2, TimeUnit.SECONDS));
            finish.countDown();
            assertEquals("2026-12-31", install.get(12, TimeUnit.SECONDS).date);
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
    }

    @Test public void readersCanSeeCurrentSnapshotWhileProjectionIsBusy() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        OpenLibraryRatings data = OpenLibraryRatings.get(app);
        OpenLibraryRatings.Snapshot snapshot = data.install(pack("2026-11-30", 1), count -> {});
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch projecting = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (CatalogDb catalog = new CatalogDb(app, null)) {
            String key = "projection-source";
            Inpx.Book entry = new Inpx.Book("Book 1", "Author Name", "", "", "en", "books.zip", "1.fb2",
                    12);
            catalog.replaceDirect(key, Collections.singletonList(entry));
            try {
                Future<OpenLibraryRatings.Projection> writer = workers.submit(() ->
                        data.applyTo(catalog, key, () -> true, count -> {
                            projecting.countDown();
                            try {
                                if (!finish.await(15, TimeUnit.SECONDS)) throw new AssertionError("test waited");
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(e);
                            }
                        }));
                assertTrue("writer entered projection", projecting.await(12, TimeUnit.SECONDS));
                Future<String> read = workers.submit(() -> data.current().token);
                assertEquals(snapshot.token, read.get(2, TimeUnit.SECONDS));
                finish.countDown();
                assertTrue(writer.get(12, TimeUnit.SECONDS).completed);
                assertEquals(snapshot.token, catalog.offlineRatingState(key).snapshot);
            } finally {
                finish.countDown();
                workers.shutdownNow();
                workers.awaitTermination(12, TimeUnit.SECONDS);
            }
        }
    }

    static ByteArrayInputStream pack(String date, int rows) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(("{\"booktorOpenLibraryRatings\":1,\"snapshot\":\"" + date + "\"}\n")
                    .getBytes(StandardCharsets.UTF_8));
            for (int i = 1; i <= rows; i++) {
                gzip.write(("[\"OL" + i + "W\",9,2,[\"Book " + i + "\"],[\"Author Name\"]]\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        }
        return new ByteArrayInputStream(output.toByteArray());
    }
}
