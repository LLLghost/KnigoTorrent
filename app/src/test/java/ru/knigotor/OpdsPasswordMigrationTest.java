package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, manifest = Config.NONE)
public class OpdsPasswordMigrationTest {
    private SharedPreferences preferences;
    private FakePasswordProtection protection;
    private SourceRegistry registry;

    @Before
    public void setUp() {
        preferences = RuntimeEnvironment.getApplication().getSharedPreferences("opds-migration", Context.MODE_PRIVATE);
        assertTrue(preferences.edit().clear().commit());
        protection = new FakePasswordProtection();
        registry = new SourceRegistry(preferences, protection);
    }

    @Test
    public void existingPasswordIsSealedAndOtherSourceDataIsKept() throws Exception {
        putLegacySource("https://catalog.example/opds");
        assertNotNull(registry.find("legacy"));
        JSONObject persisted = new JSONArray(preferences.getString("sources", "[]")).getJSONObject(0);
        assertFalse(persisted.has("password"));
        assertEquals("catalog", persisted.getString("name"));
        assertEquals("user", persisted.getString("username"));
        assertEquals("sealed:legacy", persisted.getString("passwordEncrypted"));
        assertEquals("old-password", registry.opdsPassword("legacy"));
        assertEquals(1, protection.seals);
    }

    @Test
    public void unavailableKeyLeavesOriginalAndRetriesWithoutUsingPlaintext() throws Exception {
        String original = putLegacySource("https://catalog.example/opds");
        protection.unavailable = true;
        assertNotNull(registry.find("legacy"));
        assertThrows(IOException.class, () -> registry.opdsPassword("legacy"));
        assertEquals(original, preferences.getString("sources", "[]"));
        assertEquals(0, protection.opens);

        protection.unavailable = false;
        assertEquals("old-password", registry.opdsPassword("legacy"));
        assertFalse(preferences.getString("sources", "[]").contains("old-password"));
    }

    @Test
    public void oldInsecureSourceIsRetainedButItsCredentialsCannotBeRead() throws Exception {
        putLegacySource("http://catalog.example/opds");
        assertNotNull(registry.find("legacy"));
        IOException error = assertThrows(IOException.class, () -> registry.opdsPassword("legacy"));
        assertTrue(error.getMessage().contains("HTTPS"));
        assertEquals(0, protection.opens);
        assertFalse(preferences.getString("sources", "[]").contains("old-password"));
    }

    @Test
    public void failedProtectionDoesNotPersistNewPasswordOrReplaceExistingSetting() throws Exception {
        SourceRegistry.Source original = registry.addOpds("original", "https://catalog.example/opds", "", "");
        String stored = preferences.getString("sources", "[]");
        protection.unavailable = true;
        assertThrows(IOException.class, () -> registry.addOpds("replacement", "https://catalog.example/opds", "user", "new-password"));
        assertEquals(stored, preferences.getString("sources", "[]"));
        assertEquals("original", registry.find(original.id).name);
    }

    private String putLegacySource(String url) throws Exception {
        String original = new JSONArray().put(new JSONObject().put("id", "legacy").put("name", "catalog")
                .put("url", url).put("username", "user").put("password", "old-password")).toString();
        assertTrue(preferences.edit().putString("sources", original).commit());
        return original;
    }

    private static final class FakePasswordProtection implements SourceRegistry.PasswordProtection {
        boolean unavailable;
        int seals;
        int opens;

        @Override
        public String seal(String sourceId, String password) throws IOException {
            if (password.isEmpty()) return "";
            if (unavailable) throw new IOException("Keystore unavailable");
            seals++;
            return "sealed:" + sourceId;
        }

        @Override
        public String open(String sourceId, String encrypted) throws IOException {
            opens++;
            if (!("sealed:" + sourceId).equals(encrypted)) throw new IOException("Wrong source");
            return "old-password";
        }
    }
}
