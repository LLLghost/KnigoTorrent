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
import java.util.HashMap;
import java.util.Map;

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
        assertEquals(0, protection.seals);
        registry.migrateLegacyPasswords();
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
        registry.migrateLegacyPasswords();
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

    @Test
    public void unavailableLegacyPasswordDoesNotBlockUnrelatedChanges() throws Exception {
        putLegacySource("https://catalog.example/opds");
        protection.blockedSource = "legacy";
        SourceRegistry.Source publicFeed = registry.addOpds("public", "http://public.example/opds", "", "");
        SourceRegistry.Source protectedFeed = registry.addOpds("protected", "https://other.example/opds",
                "other-user", "different-password");
        assertEquals("different-password", registry.opdsPassword(protectedFeed.id));
        registry.disconnect(publicFeed.id);
        assertEquals(2, registry.all().size());
        JSONObject legacy = new JSONArray(preferences.getString("sources", "[]")).getJSONObject(0);
        assertEquals("old-password", legacy.getString("password"));
        assertFalse(preferences.getString("sources", "[]").contains("different-password"));

        assertThrows(IOException.class, () -> registry.opdsPassword("legacy"));
        protection.blockedSource = null;
        assertEquals("old-password", registry.opdsPassword("legacy"));
    }

    @Test
    public void backgroundMigrationContinuesAfterAnUnsealableRecord() throws Exception {
        String single = putLegacySource("https://catalog.example/opds");
        JSONArray multiple = new JSONArray(single);
        multiple.put(new JSONObject().put("id", "second").put("name", "second")
                .put("url", "https://second.example/opds").put("username", "user").put("password", "second-password"));
        assertTrue(preferences.edit().putString("sources", multiple.toString()).commit());
        protection.blockedSource = "legacy";
        registry.migrateLegacyPasswords();
        JSONArray persisted = new JSONArray(preferences.getString("sources", "[]"));
        assertEquals("old-password", persisted.getJSONObject(0).getString("password"));
        assertFalse(persisted.getJSONObject(1).has("password"));
        assertEquals("second-password", registry.opdsPassword("second"));
    }

    private String putLegacySource(String url) throws Exception {
        String original = new JSONArray().put(new JSONObject().put("id", "legacy").put("name", "catalog")
                .put("url", url).put("username", "user").put("password", "old-password")).toString();
        assertTrue(preferences.edit().putString("sources", original).commit());
        return original;
    }

    private static final class FakePasswordProtection implements SourceRegistry.PasswordProtection {
        boolean unavailable;
        String blockedSource;
        int seals;
        int opens;
        private final Map<String, String> actualPasswords = new HashMap<>();

        @Override
        public String seal(String sourceId, String password) throws IOException {
            if (password.isEmpty()) return "";
            if (unavailable || sourceId.equals(blockedSource)) throw new IOException("Keystore unavailable");
            seals++;
            String encrypted = "sealed:" + sourceId;
            actualPasswords.put(encrypted, password);
            return encrypted;
        }

        @Override
        public String open(String sourceId, String encrypted) throws IOException {
            opens++;
            if (!("sealed:" + sourceId).equals(encrypted) || !actualPasswords.containsKey(encrypted)) {
                throw new IOException("Wrong source or unknown password envelope");
            }
            return actualPasswords.get(encrypted);
        }
    }
}
