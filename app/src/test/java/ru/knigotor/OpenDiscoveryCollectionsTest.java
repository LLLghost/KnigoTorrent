package ru.knigotor;

import org.json.JSONException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public final class OpenDiscoveryCollectionsTest {
    @Test public void subjectsUseNestedAuthorsAndRequireAnIdentifiableWork() throws JSONException {
        String json = "{\"works\":["
                + "{\"key\":\"/works/OL101W\",\"title\":\" Orchard\\n Journal \","
                + "\"authors\":[{\"name\":\"Ada North\"},{\"name\":\"Mira Finch\"},{\"name\":\"Ada North\"}]},"
                + "{\"key\":\"OL101W\",\"title\":\"Duplicate key\",\"authors\":[{\"name\":\"Ada North\"}]},"
                + "{\"key\":\"OL102W\",\"title\":\"Orchard Journal\","
                + "\"authors\":[{\"name\":\"Mira Finch\"},{\"name\":\"Ada North\"}]},"
                + "{\"title\":\"Missing author\",\"authors\":[{\"name\":null}]},"
                + "{\"title\":12,\"authors\":[{\"name\":\"Ada North\"}]}"
                + "]}";
        List<OpenDiscoveryCollections.Entry> entries = OpenDiscoveryCollections.parseSubjects(json);
        assertEquals(1, entries.size());
        assertEquals("Orchard Journal", entries.get(0).title);
        assertEquals(Arrays.asList("Ada North", "Mira Finch"), entries.get(0).authors);
    }

    @Test public void awardSearchUsesAuthorNamesAndKeepsProviderOrder() throws JSONException {
        String json = "{\"docs\":["
                + "{\"key\":\"/works/OL201W\",\"title\":\"Night Glass\","
                + "\"author_name\":[\"Jules Carter\",null,42,\"\"]},"
                + "{\"key\":\"/works/OL202W\",\"title\":\"Map of Rain\",\"author_name\":[\"Lee Griffith\"]},"
                + "{\"key\":\"/works/OL203W\",\"title\":\"Empty\",\"author_name\":[]}]}";
        List<OpenDiscoveryCollections.Entry> entries = OpenDiscoveryCollections.parseSearch(json);
        assertEquals(2, entries.size());
        assertEquals("Night Glass", entries.get(0).title);
        assertEquals(Arrays.asList("Jules Carter"), entries.get(0).authors);
        assertEquals("Map of Rain", entries.get(1).title);
    }

    @Test(expected = JSONException.class)
    public void malformedPayloadIsNotAcceptedAsAnEmptyFeed() throws JSONException {
        OpenDiscoveryCollections.parseSubjects("{\"error\":\"temporarily unavailable\"}");
    }
}
