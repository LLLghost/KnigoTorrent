package ru.knigotor;

import android.app.job.JobInfo;
import android.net.NetworkCapabilities;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.HttpsURLConnection;

import ru.knigotor.core.Inpx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class RatingsPackDownloadTest {
    @Test public void verifiesRedirectedDownloadThenSkipsSameSnapshotAndKeepsCacheOnBadChecksum()
            throws Exception {
        android.content.Context context = RuntimeEnvironment.getApplication();
        byte[] first = pack("2026-11-30");
        AtomicInteger assets = new AtomicInteger();
        RatingsPackDownload.Result installed = invoke(context, "2026-11-30", sha(first), first, assets);
        assertTrue(installed.downloaded);
        assertEquals("2026-11-30", installed.snapshot.date);
        assertEquals(1, assets.get());

        RatingsPackDownload.Result same = invoke(context, "2026-11-30", sha(first), first, assets);
        assertFalse(same.downloaded);
        assertEquals(installed.snapshot.token, same.snapshot.token);
        assertEquals(1, assets.get());

        byte[] later = pack("2026-12-31");
        try {
            invoke(context, "2026-12-31", sha(first), later, assets);
            fail("Wrong checksum must not be installed");
        } catch (IOException expected) {
            assertEquals("2026-11-30", OpenLibraryRatings.get(context).current().date);
            assertEquals(2, assets.get());
        }
        try {
            invoke(context, "2027-01-31", sha(later), later, assets);
            fail("Manifest and pack dates must agree");
        } catch (IOException expected) {
            assertEquals("2026-11-30", OpenLibraryRatings.get(context).current().date);
        }
    }

    @Test public void cancelMatchingDoesNotReportSuccessAndRetryDoesNotRedownloadPack()
            throws Exception {
        android.content.Context context = RuntimeEnvironment.getApplication();
        String key = "1111111111111111111111111111111111111111";
        CatalogDb catalog = fixtureCatalog(context, key);
        byte[] data = pack("2026-12-08");
        String hash = sha(data);
        AtomicInteger assets = new AtomicInteger();
        AtomicBoolean allowed = new AtomicBoolean(true);
        try {
            invoke(context, "2026-12-08", hash, data, assets, allowed::get, n -> allowed.set(false));
            fail("Canceled matching must not appear to have checked the ratings pack");
        } catch (InterruptedIOException expected) {
            assertEquals("", catalog.offlineRatingState(key).snapshot);
            assertEquals("2026-12-08", OpenLibraryRatings.get(context).current().date);
            assertEquals(1, assets.get());
        }

        RatingsPackDownload.Result retry = invoke(context, "2026-12-08", hash, data, assets);
        assertFalse(retry.downloaded);
        assertEquals(retry.snapshot.token, catalog.offlineRatingState(key).snapshot);
        assertEquals(1, assets.get());
    }

    @Test public void catalogReplacementDuringMatchingLeavesCheckIncomplete() throws Exception {
        android.content.Context context = RuntimeEnvironment.getApplication();
        String key = "2222222222222222222222222222222222222222";
        CatalogDb catalog = fixtureCatalog(context, key);
        String healthyKey = "3333333333333333333333333333333333333333";
        SourceRegistry.get(context).addLegacy(healthyKey, "Healthy fixture catalog");
        CatalogDb healthy = CatalogStores.open(context, healthyKey);
        healthy.replaceDirect(healthyKey, Collections.singletonList(fixtureBook()));
        byte[] data = pack("2026-12-10");
        String hash = sha(data);
        AtomicInteger assets = new AtomicInteger();
        AtomicBoolean replaced = new AtomicBoolean(false);
        long originalRevision = catalog.offlineRatingState(key).revision;
        try {
            invoke(context, "2026-12-10", hash, data, assets, () -> true, n -> {
                if (replaced.getAndSet(true)) return;
                try {
                    catalog.replaceDirect(key, Collections.singletonList(fixtureBook()));
                    assertTrue(catalog.offlineRatingState(key).revision > originalRevision);
                } catch (IOException impossible) {
                    throw new AssertionError(impossible);
                }
            });
            fail("Changing a catalog revision must leave the ratings check incomplete");
        } catch (InterruptedIOException unexpected) {
            fail("The catalog changed without canceling the worker");
        } catch (IOException expected) {
            assertTrue(replaced.get());
            assertEquals("", catalog.offlineRatingState(key).snapshot);
            assertEquals(OpenLibraryRatings.get(context).current().token, healthy.offlineRatingState(healthyKey).snapshot);
            assertNotNull(healthy.rating(healthyKey, fixtureBook()).score);
            assertEquals(1, assets.get());
        }

        RatingsPackDownload.Result retry = invoke(context, "2026-12-10", hash, data, assets);
        assertFalse(retry.downloaded);
        assertEquals(retry.snapshot.token, catalog.offlineRatingState(key).snapshot);
        assertEquals(1, assets.get());
    }

    private static CatalogDb fixtureCatalog(android.content.Context context, String key) throws IOException {
        SourceRegistry registry = SourceRegistry.get(context);
        for (SourceRegistry.Source old : registry.all()) registry.disconnect(old.id);
        registry.addLegacy(key, "Fixture catalog");
        CatalogDb catalog = CatalogStores.open(context, key);
        catalog.replaceDirect(key, Collections.singletonList(fixtureBook()));
        return catalog;
    }

    private static Inpx.Book fixtureBook() {
        return new Inpx.Book("Fixture", "Example Author", "", "", "en", "books.zip", "fixture.fb2",
                13);
    }

    @Test public void restrictsRedirectsAndSchedulesOnlyUnmeteredWifi() throws Exception {
        assertFalse(RatingsPackDownload.permitted(new URI("http://release-assets.githubusercontent.com/asset")));
        assertFalse(RatingsPackDownload.permitted(new URI("https://release-assets.githubusercontent.com.example.org/asset")));
        assertFalse(RatingsPackDownload.permitted(new URI("https://github.com/other/repo/releases/download/data/asset")));
        assertTrue(RatingsPackDownload.permitted(new URI("https://release-assets.githubusercontent.com/pinned")));
        JobInfo job = RatingsPackJobService.spec(RuntimeEnvironment.getApplication(), RatingsPackJobService.PERIODIC);
        assertTrue(job.isPeriodic());
        assertTrue(job.isPersisted());
        assertNotNull(job.getRequiredNetwork());
        assertTrue(job.getRequiredNetwork().hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
        assertTrue(job.getRequiredNetwork().hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
    }

    private static RatingsPackDownload.Result invoke(android.content.Context context, String date, String hash,
                                                     byte[] pack, AtomicInteger assets) throws IOException {
        return invoke(context, date, hash, pack, assets, () -> true, n -> {});
    }

    private static RatingsPackDownload.Result invoke(android.content.Context context, String date, String hash,
                                                     byte[] pack, AtomicInteger assets, BooleanSupplier allowed,
                                                     LongConsumer matching) throws IOException {
        byte[] manifest = ("{\"version\":1,\"snapshot\":\"" + date
                + "\",\"asset\":\"open-library-ratings-" + date + ".jsonl.gz\",\"bytes\":"
                + pack.length + ",\"sha256\":\"" + hash + "\"}").getBytes(StandardCharsets.UTF_8);
        return RatingsPackDownload.update(context, url -> {
            if (url.getPath().endsWith("/manifest-v1.json")) return new Reply(url, 200, null, manifest);
            if (url.getHost().equals("github.com")) {
                return new Reply(url, 302, "https://release-assets.githubusercontent.com/fixture", new byte[0]);
            }
            assets.incrementAndGet();
            return new Reply(url, 200, null, pack);
        }, allowed, n -> {}, n -> {}, () -> {}, matching);
    }

    private static byte[] pack(String date) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(data)) {
            gzip.write(("{\"booktorOpenLibraryRatings\":1,\"snapshot\":\"" + date + "\"}\n"
                    + "[\"OL1W\",4,1,[\"Fixture\"],[\"Example Author\"]]\n").getBytes(StandardCharsets.UTF_8));
        }
        return data.toByteArray();
    }

    private static String sha(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) hex.append(String.format(Locale.ROOT, "%02x", b));
        return hex.toString();
    }

    private static final class Reply extends HttpsURLConnection {
        private final int status;
        private final String location;
        private final byte[] body;

        Reply(URL url, int status, String location, byte[] body) {
            super(url);
            this.status = status;
            this.location = location;
            this.body = body;
        }

        @Override public int getResponseCode() { return status; }
        @Override public String getHeaderField(String name) { return "Location".equalsIgnoreCase(name) ? location : null; }
        @Override public long getContentLengthLong() { return body.length; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(body); }
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public String getCipherSuite() { return ""; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
    }
}
