package ru.knigotor;

import android.content.Context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import ru.knigotor.core.Fb2Converter;
import ru.knigotor.core.Inpx;
import ru.knigotor.core.SparseZip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class OfflineCatalogPipelineTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void importsIndexFindsBookAndExtractsItsContents() throws IOException {
        // Original fictional test data; the ZIP/INPX files only exist while this test runs.
        String title = "Лунный переплёт";
        byte[] book = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\">"
                + "<body><section><p>Библиотекарь привёз на Луну запасной переплёт.</p>"
                + "</section></body></FictionBook>").getBytes(StandardCharsets.UTF_8);
        File archive = temporary.newFile("fixture-books.zip");
        writeZip(archive, "fixture.fb2", book);

        File index = temporary.newFile("fixture.inpx");
        // Standard INPX column order. The .inp entry name selects the payload archive.
        String row = String.join("\u0004", "Лунная,Мира,", "sf", title, "", "", "fixture",
                Integer.toString(book.length), "1", "0", "fb2", "2026-01-01", "ru", "", "");
        writeZip(index, "fixture-books.inp", (row + "\n").getBytes(StandardCharsets.UTF_8));

        Context context = RuntimeEnvironment.getApplication();
        String source = "synthetic-catalog";
        // An in-memory Android SQLite/FTS4 database; no application state or network is needed.
        try (CatalogDb database = new CatalogDb(context, null)) {
            assertEquals(1L, database.replaceCatalog(source, index));
            assertTrue(database.search(source, "несуществующееслово", 10, 0).isEmpty());

            List<Inpx.Book> matches = database.search(source, "ЛУННЫЙ", 10, 0);
            assertEquals(1, matches.size());
            Inpx.Book found = matches.get(0);
            assertEquals(title, found.title);
            assertEquals(archive.getName(), found.archive);
            assertEquals("fixture.fb2", found.file);
            assertEquals("ru", found.language);
            assertEquals(book.length, found.size);

            ByteArrayOutputStream extracted = new ByteArrayOutputStream();
            File selectedArchive = new File(temporary.getRoot(), found.archive);
            try (RandomAccessFile file = new RandomAccessFile(selectedArchive, "r")) {
                SparseZip.extract((offset, bytes, start, length) -> {
                    file.seek(offset);
                    file.readFully(bytes, start, length);
                }, file.length(), found.file, extracted);
            }
            assertArrayEquals(book, extracted.toByteArray());

            File selectedFb2 = temporary.newFile("selected.fb2");
            java.nio.file.Files.write(selectedFb2.toPath(), extracted.toByteArray());
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            Fb2Converter.toText(selectedFb2, plain, found.title);
            String text = new String(plain.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(text.startsWith(title));
            assertTrue(text.contains("Библиотекарь привёз на Луну запасной переплёт."));

            File epub = temporary.newFile("selected.epub");
            try (FileOutputStream output = new FileOutputStream(epub)) {
                Fb2Converter.toEpub(selectedFb2, output, found.title);
            }
            try (ZipFile output = new ZipFile(epub)) {
                ZipEntry first = output.entries().nextElement();
                assertEquals("mimetype", first.getName());
                assertEquals(ZipEntry.STORED, first.getMethod());
                assertTrue(output.getEntry("META-INF/container.xml") != null);
                try (java.io.InputStream input = output.getInputStream(output.getEntry("EPUB/package.opf"))) {
                    assertTrue(new String(input.readAllBytes(), StandardCharsets.UTF_8).contains(title));
                }
            }
        }
    }

    private static void writeZip(File file, String name, byte[] contents) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(contents);
            zip.closeEntry();
        }
    }
}
