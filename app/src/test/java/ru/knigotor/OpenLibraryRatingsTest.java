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
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import ru.knigotor.core.Inpx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class OpenLibraryRatingsTest {
    @Test public void projectsExactLocalRatingsWithoutOverwritingOnlineOrMatchingAmbiguousWorks() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        OpenLibraryRatings source = OpenLibraryRatings.get(app);
        assertEquals(5L, source.install(pack("2026-11-30",
                "[\"OL1W\",17,4,[\"Лунный переплёт\",\"Lunar Binding\"],[\"Мира Лунная\"]]",
                "[\"OL2W\",5,1,[\"Сохранить Фантлаб\"],[\"Мира Лунная\"]]",
                "[\"OL3W\",4,1,[\"Тёзки\"],[\"Мира Лунная\"]]",
                "[\"OL4W\",3,1,[\"Тёзки\"],[\"Мира Лунная\"]]",
                "[\"OL5W\",8,2,[\"The new book\"],[\"Мира Лунная\"]]"), n -> {}).works);

        try (CatalogDb db = new CatalogDb(app, null)) {
            String key = "source-fixture";
            Inpx.Book local = book("Лунный переплет", "Лунная Мира", "1");
            Inpx.Book online = book("Сохранить Фантлаб", "Лунная Мира", "2");
            Inpx.Book ambiguous = book("Тёзки", "Лунная Мира", "3");
            Inpx.Book wrongAuthor = book("Лунный переплет", "Другая Лунная", "4");
            Inpx.Book uncovered = book("Пропущенная книга", "Лунная Мира", "5");
            db.replaceDirect(key, Arrays.asList(local, online, ambiguous, wrongAuthor, uncovered));
            db.saveRating(key, new CatalogDb.Rating(online.archive, online.file, 9.1, 27,
                    "Фантлаб", "https://fantlab.ru/work1", 1));

            OpenLibraryRatings.Projection projection = source.applyTo(db, key, () -> true, n -> {});
            assertTrue(projection.completed);
            assertEquals(1, projection.matched);
            CatalogDb.Rating rating = db.rating(key, local);
            assertEquals(8.5, rating.score, 0.00001);
            assertEquals(4L, rating.votes);
            assertEquals("https://openlibrary.org/works/OL1W", rating.url);
            assertEquals("Фантлаб", db.rating(key, online).provider);
            assertNull(db.rating(key, ambiguous));
            assertNull(db.rating(key, wrongAuthor));

            db.saveRating(key, new CatalogDb.Rating(local.archive, local.file, null, 0,
                    CatalogDb.UNMATCHED_RATING, "", System.currentTimeMillis() + 1));
            assertEquals(OpenLibraryRatings.PROVIDER, db.rating(key, local).provider);
            List<Inpx.Book> pending = db.unrated(key, "", "", "", "", null, 0, 20);
            assertFalse(pending.stream().anyMatch(b -> b.sameBook(local)));
            assertTrue(pending.stream().anyMatch(b -> b.sameBook(uncovered)));
            assertEquals(0, source.applyTo(db, key, () -> true, n -> {}).matched);

            long revision = db.offlineRatingState(key).revision;
            Inpx.Book added = book("The New Book", "Мира Лунная", "6");
            db.replaceDirect(key, Arrays.asList(local, added));
            assertEquals(-1, db.saveOfflineRatings(key, revision, java.util.Collections.emptyList()));
            assertTrue(source.applyTo(db, key, () -> true, n -> {}).completed);
            assertEquals(8, db.rating(key, added).score, 0.00001);

            try {
                source.install(pack("2026-12-01",
                        "[\"OL9W\",10,2,[\"Title\"],[\"Author\"]]",
                        "[\"OL10W\",999,2,[\"Title\"],[\"Author\"]]"), n -> {});
                fail("An invalid snapshot must not replace the old one");
            } catch (IOException expected) {
                assertEquals("2026-11-30", source.current().date);
                assertEquals(5L, source.current().works);
            }
        }
    }

    private static Inpx.Book book(String title, String author, String id) {
        return new Inpx.Book(title, author, "", "", "ru", "books.zip", id + ".fb2", 1024);
    }

    private static ByteArrayInputStream pack(String date, String... rows) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(("{\"booktorOpenLibraryRatings\":1,\"snapshot\":\"" + date + "\"}\n"
                    + String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }
}
