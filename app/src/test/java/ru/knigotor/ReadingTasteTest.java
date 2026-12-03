package ru.knigotor;

import android.content.Context;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class ReadingTasteTest {
    private Context context;

    @Before public void clearHistory() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("reading-taste-v1", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test public void repeatDownloadDoesNotInflateOrRefreshGenreWeight() {
        String workKey = "book\0example work\0example author";
        ReadingTaste.record(context, workKey, ": SF:sf:sf_space:");
        assertEquals(Integer.valueOf(3), ReadingTaste.weights(context).get("sf"));
        for (int i = 0; i < 20; i++) {
            ReadingTaste.record(context, "adventure-" + i, "adventure");
        }
        Map<String, Integer> before = ReadingTaste.weights(context);
        assertEquals(Integer.valueOf(2), before.get("sf"));
        assertEquals(Integer.valueOf(2), before.get("sf_space"));
        ReadingTaste.record(context, workKey, ":sf:other:");
        assertEquals(before, ReadingTaste.weights(context));
        String saved = context.getSharedPreferences("reading-taste-v1", Context.MODE_PRIVATE)
                .getString("history", "");
        assertFalse(saved.contains("example work"));
        assertFalse(saved.contains("example author"));
    }

    @Test public void historyIsBoundedAndBooksWithoutGenresDoNotDisplaceIt() {
        ReadingTaste.record(context, "first", "expired");
        for (int i = 0; i < 199; i++) {
            ReadingTaste.record(context, "work-" + i, "known");
        }
        ReadingTaste.record(context, "unknown-work", " : unknown : ");
        Map<String, Integer> weights = ReadingTaste.weights(context);
        assertTrue(weights.containsKey("expired"));
        assertEquals(Integer.valueOf(289), weights.get("known"));
        ReadingTaste.record(context, "second", "new_genre");
        assertFalse(ReadingTaste.weights(context).containsKey("expired"));
        assertEquals(Integer.valueOf(3), ReadingTaste.weights(context).get("new_genre"));
    }
}
