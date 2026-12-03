package ru.knigotor;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.fakes.RoboCursor;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class OpdsDocumentPickerTest {
    @Test
    public void recreatedActivityConsumesEarlyPickerCancellation() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        SourceRegistry.Source source = SourceRegistry.get(app).addOpds(
                "Fixture OPDS", "https://127.0.0.1:1/opds-fixture", "", "");
        File temporary = File.createTempFile("opds-export-", ".fb2", app.getCacheDir());
        Files.write(temporary.toPath(), new byte[]{19, 23});
        Intent intent = new Intent(app, OpdsActivity.class).putExtra(OpdsActivity.EXTRA_SOURCE_ID, source.id);

        try (ActivityController<OpdsActivity> controller = Robolectric.buildActivity(OpdsActivity.class, intent)
                .create(exportState(temporary)).start()) {
            assertTrue(temporary.isFile());
            // Android can deliver the outstanding picker result now, before catalog loading completes.
            controller.get().onActivityResult(1, Activity.RESULT_CANCELED, null);
            assertFalse("A canceled save must discard its temporary file immediately", temporary.exists());
        } finally {
            Files.deleteIfExists(temporary.toPath());
            SourceRegistry.get(app).disconnect(source.id);
        }
    }

    @Test
    public void recreatedActivitySavesAndAcknowledgesTheFileWithoutItsCatalog() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        File temporary = File.createTempFile("opds-export-", ".fb2", app.getCacheDir());
        byte[] contents = {19, 23};
        Files.write(temporary.toPath(), contents);
        Uri target = Uri.parse("content://opds-test-documents/renamed.fb2");
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        shadowOf(app.getContentResolver()).registerOutputStream(target, stream);
        RoboCursor metadata = new RoboCursor();
        metadata.setColumnNames(Collections.singletonList(OpenableColumns.DISPLAY_NAME));
        metadata.setResults(new Object[][]{{"Renamed by picker.fb2"}});
        shadowOf(app.getContentResolver()).setCursor(target, metadata);
        Intent intent = new Intent(app, OpdsActivity.class)
                .putExtra(OpdsActivity.EXTRA_SOURCE_ID, "disconnected-opds-test");

        try (ActivityController<OpdsActivity> controller = Robolectric.buildActivity(OpdsActivity.class, intent)
                .create(exportState(temporary)).start()) {
            OpdsActivity activity = controller.get();
            activity.onActivityResult(1, Activity.RESULT_OK, new Intent().setData(target));
            ExecutorService worker = ReflectionHelpers.getField(activity, "io");
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            TextView status = ReflectionHelpers.getField(activity, "statusText");
            assertEquals(UiLanguage.text(R.string.opds_saved, "Renamed by picker.fb2"), status.getText().toString());
            assertArrayEquals(contents, stream.toByteArray());
            assertFalse(temporary.exists());
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private static Bundle exportState(File temporary) {
        Bundle state = new Bundle();
        state.putString("export_file", temporary.getName());
        state.putString("export_name", "book.fb2");
        state.putString("export_title", "Book");
        state.putString("export_mime", "application/x-fictionbook+xml");
        return state;
    }
}
