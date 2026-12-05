package ru.knigotor;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;

/** Downloads only publisher-controlled snapshots; catalogs and download history are never sent. */
final class RatingsPackDownload {
    private static final URI BASE = URI.create("https://github.com/LLLghost/KnigoTorrent/releases/download/ratings-data/");
    private static final ReentrantLock SYNC = new ReentrantLock();
    private static final int MANIFEST_LIMIT = 4096;
    private static final long PACK_LIMIT = 60L * 1024 * 1024;
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern CHECKSUM = Pattern.compile("[a-f0-9]{64}");

    private RatingsPackDownload() {}

    interface Connection {
        URLConnection open(URL url) throws IOException;
    }

    static final class Manifest {
        final String date, name, sha256;
        final long bytes;

        Manifest(String date, String name, String sha256, long bytes) {
            this.date = date;
            this.name = name;
            this.sha256 = sha256;
            this.bytes = bytes;
        }
    }

    static Manifest parse(String text) throws IOException {
        try {
            JSONObject m = new JSONObject(text);
            String date = m.getString("snapshot");
            String name = m.getString("asset");
            String hash = m.getString("sha256");
            long count = m.getLong("bytes");
            if (m.getInt("version") != 1 || !DATE.matcher(date).matches()
                    || !name.equals("open-library-ratings-" + date + ".jsonl.gz")
                    || !CHECKSUM.matcher(hash).matches() || count < 1 || count > PACK_LIMIT) {
                throw new IOException("Invalid ratings manifest");
            }
            LocalDate.parse(date);
            return new Manifest(date, name, hash, count);
        } catch (JSONException | DateTimeParseException e) {
            throw new IOException("Invalid ratings manifest");
        }
    }

    static final class Result {
        final OpenLibraryRatings.Snapshot snapshot;
        final boolean downloaded;
        final long matched;

        Result(OpenLibraryRatings.Snapshot snapshot, boolean downloaded, long matched) {
            this.snapshot = snapshot;
            this.downloaded = downloaded;
            this.matched = matched;
        }
    }

    // A manual request and a background update must not try to install the same pack together.
    static Result update(Context context, Connection open, BooleanSupplier allowed,
                         LongConsumer transfer, LongConsumer imported) throws IOException {
        return update(context, open, allowed, transfer, imported, () -> {}, n -> {});
    }

    static Result update(Context context, Connection open, BooleanSupplier allowed,
                         LongConsumer transfer, LongConsumer imported, Runnable waiting,
                         LongConsumer matching) throws IOException {
        if (!allowed.getAsBoolean()) throw new InterruptedIOException();
        if (!SYNC.tryLock()) {
            waiting.run();
            try {
                while (!SYNC.tryLock(250, TimeUnit.MILLISECONDS)) {
                    if (!allowed.getAsBoolean()) throw new InterruptedIOException();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
        try {
            return updateLocked(context, open, allowed, transfer, imported, matching);
        } finally {
            SYNC.unlock();
        }
    }

    private static Result updateLocked(Context context, Connection open, BooleanSupplier allowed,
                                       LongConsumer transfer, LongConsumer imported,
                                       LongConsumer matching) throws IOException {
        if (!allowed.getAsBoolean()) throw new InterruptedIOException();
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        read(BASE.resolve("manifest-v1.json"), open, allowed, deadline, MANIFEST_LIMIT, null,
                (buffer, count) -> json.write(buffer, 0, count));
        Manifest manifest = parse(json.toString(StandardCharsets.UTF_8.name()));
        OpenLibraryRatings ratings = OpenLibraryRatings.get(context);
        OpenLibraryRatings.Snapshot current = ratings.current();
        boolean downloaded = false;
        if (current == null || current.date.compareTo(manifest.date) < 0) {
            File temp = File.createTempFile("ol-download-", ".gz", context.getCacheDir());
            try {
                MessageDigest digest = digest();
                long[] bytes = {0};
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    read(BASE.resolve(manifest.name), open, allowed, deadline, manifest.bytes, manifest.bytes,
                            (buffer, count) -> {
                                out.write(buffer, 0, count);
                                digest.update(buffer, 0, count);
                                bytes[0] += count;
                                transfer.accept(bytes[0]);
                            });
                }
                if (bytes[0] != manifest.bytes || !manifest.sha256.equals(hex(digest.digest()))) {
                    throw new IOException("Ratings pack checksum mismatch");
                }
                check(allowed, deadline);
                try (FileInputStream input = new FileInputStream(temp)) {
                    current = ratings.installDownloaded(input, imported, manifest.date, allowed);
                }
                downloaded = true;
            } finally {
                temp.delete();
            }
        }
        long matched = 0;
        boolean[] wrotePage = {false};
        Set<String> seen = new HashSet<>();
        try {
            Exception failure = null;
            for (SourceRegistry.Source source : SourceRegistry.get(context).all()) {
                checkAllowed(allowed);
                if (source.opds()) continue;
                try {
                    String key = CatalogStores.indexedKey(context, source);
                    if (key == null || !seen.add(key)) continue;
                    OpenLibraryRatings.Projection projection = ratings.applyTo(
                            CatalogStores.open(context, key), key, allowed, count -> {
                                wrotePage[0] = true;
                                matching.accept(count);
                            });
                    matched += projection.matched;
                    checkAllowed(allowed);
                    if (!projection.completed && failure == null) {
                        failure = new IOException("Local ratings projection incomplete");
                    }
                } catch (InterruptedIOException interrupted) {
                    throw interrupted;
                } catch (IOException | RuntimeException incomplete) {
                    checkAllowed(allowed);
                    if (failure == null) failure = incomplete;
                }
            }
            checkAllowed(allowed);
            if (failure != null) throw new ProjectionIncompleteException(failure);
            return new Result(current, downloaded, matched);
        } finally {
            // Projection commits each page independently. Already written scores
            // are useful even if cancellation prevented checking the rest.
            if (matched > 0 || wrotePage[0]) BackgroundRatings.scoresChanged();
        }
    }

    static final class ProjectionIncompleteException extends IOException {
        ProjectionIncompleteException(Throwable cause) {
            super("Local ratings matching incomplete", cause);
        }
    }

    private static void checkAllowed(BooleanSupplier allowed) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || !allowed.getAsBoolean()) {
            throw new InterruptedIOException();
        }
    }

    private interface Bytes {
        void write(byte[] buffer, int count) throws IOException;
    }

    private static void read(URI url, Connection open, BooleanSupplier allowed, long deadline, long maximum,
                             Long expected, Bytes writer) throws IOException {
        for (int hop = 0; hop <= 4; hop++) {
            check(allowed, deadline);
            if (!permitted(url)) throw new IOException("Untrusted ratings download host");
            URLConnection raw = open.open(url.toURL());
            if (!(raw instanceof HttpsURLConnection)) throw new IOException("HTTPS required");
            HttpsURLConnection connection = (HttpsURLConnection) raw;
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(12_000);
                connection.setReadTimeout(12_000);
                connection.setRequestProperty("Accept-Encoding", "identity");
                connection.setRequestProperty("User-Agent", "Booktor Android");
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String redirect = connection.getHeaderField("Location");
                    if (redirect == null) throw new IOException("Missing ratings redirect");
                    try {
                        url = url.resolve(redirect);
                    } catch (IllegalArgumentException invalid) {
                        throw new IOException("Invalid ratings redirect");
                    }
                    continue;
                }
                long length = connection.getContentLengthLong();
                if (status != 200 || length > maximum || (expected != null && length >= 0 && length != expected)) {
                    throw new IOException("Ratings download unavailable");
                }
                long count = 0;
                try (InputStream in = connection.getInputStream()) {
                    byte[] buffer = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        check(allowed, deadline);
                        count += n;
                        if (count > maximum) throw new IOException("Ratings download exceeds its limit");
                        writer.write(buffer, n);
                    }
                }
                if (expected != null && count != expected) throw new IOException("Incomplete ratings pack");
                return;
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many ratings redirects");
    }

    static boolean permitted(URI url) {
        if (!"https".equals(url.getScheme()) || url.getHost() == null || url.getRawUserInfo() != null
                || url.getPort() != -1 || url.getRawFragment() != null) return false;
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if ("github.com".equals(host)) return url.getPath().startsWith(BASE.getPath());
        return "release-assets.githubusercontent.com".equals(host)
                || "objects.githubusercontent.com".equals(host);
    }

    private static void check(BooleanSupplier allowed, long deadline) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || !allowed.getAsBoolean()
                || System.nanoTime() >= deadline) throw new InterruptedIOException();
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        String digits = "0123456789abcdef";
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 255;
            out[i * 2] = digits.charAt(v >>> 4);
            out[i * 2 + 1] = digits.charAt(v & 15);
        }
        return new String(out);
    }
}
