package ru.knigotor;

import android.app.Activity;
import android.app.Application;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.widget.ListView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.shadows.ShadowAlertDialog;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import ru.knigotor.core.TorrentCollectionImport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class IndexDocumentPickerTest {
    @Test public void restoredPickerQueuesInpxForTheOriginalSource() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        SourceRegistry registry = SourceRegistry.get(app);
        File torrent = File.createTempFile("index-picker-", ".torrent", app.getCacheDir());
        Files.write(torrent.toPath(), ("d4:infod6:lengthi1e4:name11:fixture.zip"
                + "12:piece lengthi16384e6:pieces20:00000000000000000000ee")
                .getBytes(StandardCharsets.US_ASCII));
        SourceRegistry.Source source = registry.addBundle(
                TorrentCollectionImport.discover(torrent, new File(app.getFilesDir(), "torrent")), null).get(0);
        File inpx = File.createTempFile("index-picker-", ".inpx", app.getCacheDir());
        // The worker only stages the bytes here; archive validation and indexing run in the service.
        Files.write(inpx.toPath(), new byte[]{11, 12, 13});
        Bundle state = new Bundle();
        final int requestCode;
        try (ActivityController<MainActivity> previous = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = previous.get();
            ReflectionHelpers.callInstanceMethod(activity, "sourceActions",
                    ReflectionHelpers.ClassParameter.from(SourceRegistry.Source.class, source));
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            ListView actions = dialog.getListView();
            int choice = -1;
            for (int i = 0; i < actions.getCount(); i++) {
                if (UiLanguage.text(R.string.main_import_inpx_from_this_device)
                        .contentEquals(String.valueOf(actions.getItemAtPosition(i)))) choice = i;
            }
            assertTrue("Local INPX action must be offered for this source", choice >= 0);
            actions.performItemClick(null, choice, actions.getItemIdAtPosition(choice));
            ExecutorService intake = ReflectionHelpers.getField(activity, "operations");
            intake.submit(() -> {}).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            org.robolectric.shadows.ShadowActivity.IntentForResult picker =
                    shadowOf(activity).getNextStartedActivityForResult();
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.getAction());
            requestCode = picker.requestCode;
            previous.saveInstanceState(state);
        }
        try (ActivityController<MainActivity> restored =
                     Robolectric.buildActivity(MainActivity.class).create(state).start()) {
            restored.get().onActivityResult(requestCode, Activity.RESULT_OK,
                    new Intent().setData(Uri.fromFile(inpx)));
            ExecutorService worker = ReflectionHelpers.getField(restored.get(), "operations");
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            String queued = AutomaticIndex.get(app).status(source.id);
            assertNotNull("Picker result must produce a job for the original source", queued);
            File[] staged = new File(app.getFilesDir(), "queued-indices").listFiles();
            assertNotNull(staged);
            assertEquals(1, staged.length);
            assertTrue(staged[0].isFile());
        } finally {
            AutomaticIndex.get(app).cancel(source.id);
            registry.disconnect(source.id);
            Files.deleteIfExists(inpx.toPath());
            Files.deleteIfExists(torrent.toPath());
        }
    }
}
