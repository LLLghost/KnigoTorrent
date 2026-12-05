package ru.knigotor;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Reader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.TorrentRanges;

/** Read-only rating snapshots from the official Open Library bulk data, imported into app-owned SQLite. */
final class OpenLibraryRatings extends SQLiteOpenHelper {
    static final String PROVIDER = "Open Library (offline)";
    private static final String URL = "https://openlibrary.org/works/";
    private static final Pattern WORK = Pattern.compile("OL[0-9]{1,13}W");
    private static final Pattern SNAPSHOT = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final int MAX_ROWS = 2_000_000;
    private static final int MAX_LINE = 24_576;
    private static final int MAX_PAIRS = 12_000_000;
    private static final long MAX_CHARS = 512L * 1024 * 1024;
    private static final int MAX_TITLES = 12, MAX_AUTHORS = 16, MAX_NAME = 256;
    private static final int QUERY_PAIRS = 220; // 3 bound values per pair; below Android's old 999 limit.
    private static final int PAGE_SIZE = 200;
    private static OpenLibraryRatings instance;

    static synchronized OpenLibraryRatings get(Context context) {
        Context app = context.getApplicationContext();
        if (instance == null || instance.context != app) instance = new OpenLibraryRatings(app);
        return instance;
    }

    private final Context context;
    // SQLiteOpenHelper locks its instance while opening the database. Never hold that
    // monitor across an import or a projection, or readers wait for the entire write.
    private final ReentrantLock operations = new ReentrantLock();

    private OpenLibraryRatings(Context context) {
        super(context, "open-library-ratings-v1.db", null, 1);
        this.context = context;
        setWriteAheadLoggingEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE info (id INTEGER PRIMARY KEY CHECK (id = 1), snapshot TEXT NOT NULL,"
                + " token TEXT NOT NULL, works INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE rating (work TEXT PRIMARY KEY, total INTEGER NOT NULL,"
                + " votes INTEGER NOT NULL) WITHOUT ROWID");
        db.execSQL("CREATE TABLE match (title TEXT NOT NULL, author TEXT NOT NULL, work TEXT NOT NULL,"
                + " PRIMARY KEY(title, author, work)) WITHOUT ROWID");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unknown Open Library cache version");
    }

    static final class Snapshot {
        final String date, token;
        final long works;

        Snapshot(String date, String token, long works) {
            this.date = date;
            this.token = token;
            this.works = works;
        }
    }

    Snapshot current() {
        // No empty DB file is needed until someone imports a pack.
        if (!context.getDatabasePath("open-library-ratings-v1.db").isFile()) return null;
        return current(getReadableDatabase());
    }

    private static Snapshot current(SQLiteDatabase db) {
        try (Cursor cursor = db.rawQuery("SELECT snapshot, token, works FROM info WHERE id = 1", null)) {
            return cursor.moveToFirst() ? new Snapshot(cursor.getString(0), cursor.getString(1),
                    cursor.getLong(2)) : null;
        }
    }

    // A corrupt file, interrupted transfer or SQLite failure must not replace the previous snapshot.
    Snapshot install(InputStream input, LongConsumer progress) throws IOException {
        return install(input, progress, null, () -> true);
    }

    Snapshot installDownloaded(InputStream input, LongConsumer progress, String date,
                               BooleanSupplier allowed) throws IOException {
        return install(input, progress, date, allowed);
    }

    private Snapshot install(InputStream input, LongConsumer progress, String expectedDate,
                             BooleanSupplier allowed) throws IOException {
        lockOperations();
        try {
            return installLocked(input, progress, expectedDate, allowed);
        } finally {
            operations.unlock();
        }
    }

    private Snapshot installLocked(InputStream input, LongConsumer progress, String expectedDate,
                                   BooleanSupplier allowed) throws IOException {
        if (input == null) throw invalid();
        try (Reader reader = new InputStreamReader(
                new GZIPInputStream(input, 64 * 1024), StandardCharsets.UTF_8.newDecoder())) {
            PackLines lines = new PackLines(reader);
            String first = lines.read();
            if (first == null) throw invalid();
            JSONObject header = new JSONObject(first);
            String date = header.optString("snapshot");
            if (header.optInt("booktorOpenLibraryRatings") != 1 || !SNAPSHOT.matcher(date).matches()) {
                throw invalid();
            }
            LocalDate.parse(date);
            if (expectedDate != null) {
                if (!expectedDate.equals(date)) throw invalid();
                Snapshot previous = current();
                if (previous != null && previous.date.compareTo(date) >= 0) return previous;
            }
            if (!allowed.getAsBoolean()) throw new InterruptedIOException();
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransactionNonExclusive();
            try (SQLiteStatement load = db.compileStatement("INSERT INTO rating VALUES (?, ?, ?)");
                 SQLiteStatement pair = db.compileStatement("INSERT OR IGNORE INTO match VALUES (?, ?, ?)")) {
                db.execSQL("DELETE FROM match");
                db.execSQL("DELETE FROM rating");
                long rows = 0, characters = 0, pairs = 0;
                String line;
                while ((line = lines.read()) != null) {
                    TorrentRanges.checkInterrupted();
                    if ((rows & 4095) == 0 && !allowed.getAsBoolean()) throw new InterruptedIOException();
                    characters += line.length();
                    if (++rows > MAX_ROWS || characters > MAX_CHARS) throw invalid();
                    JSONArray row = new JSONArray(line);
                    if (row.length() != 5) throw invalid();
                    String id = row.getString(0);
                    long sum = row.getLong(1), votes = row.getLong(2);
                    if (!WORK.matcher(id).matches() || votes <= 0 || votes > 100_000_000L
                            || sum < votes || sum > votes * 5) throw invalid();
                    Set<String> titles = names(row.getJSONArray(3), MAX_TITLES, false);
                    Set<String> authors = names(row.getJSONArray(4), MAX_AUTHORS, true);
                    pairs += (long) titles.size() * authors.size();
                    if (pairs > MAX_PAIRS) throw invalid();
                    load.bindString(1, id);
                    load.bindLong(2, sum);
                    load.bindLong(3, votes);
                    load.executeInsert();
                    pair.bindString(3, id);
                    for (String title : titles) {
                        pair.bindString(1, title);
                        for (String author : authors) {
                            pair.bindString(2, author);
                            pair.executeInsert();
                        }
                    }
                    if ((rows & 4095) == 0) progress.accept(rows);
                }
                if (rows == 0) throw invalid();
                TorrentRanges.checkInterrupted();
                if (!allowed.getAsBoolean()) throw new InterruptedIOException();
                Snapshot snapshot = new Snapshot(date, UUID.randomUUID().toString(), rows);
                db.execSQL("INSERT OR REPLACE INTO info VALUES (1, ?, ?, ?)",
                        new Object[]{snapshot.date, snapshot.token, snapshot.works});
                db.setTransactionSuccessful();
                return snapshot;
            } finally {
                db.endTransaction();
            }
        } catch (JSONException | IllegalStateException | android.database.SQLException
                 | DateTimeParseException | EOFException | ZipException | CharacterCodingException e) {
            throw invalid();
        }
    }

    /** Read sections in bulk, but never allocate an unbounded string from a damaged gzip pack. */
    private static final class PackLines {
        private final Reader reader;
        private final char[] buffer = new char[16 * 1024];
        private final StringBuilder line = new StringBuilder(256);
        private int position, end;

        PackLines(Reader reader) { this.reader = reader; }

        String read() throws IOException {
            line.setLength(0);
            while (true) {
                if (position >= end) {
                    end = reader.read(buffer);
                    position = 0;
                    if (end == -1) return line.length() == 0 ? null : finish();
                }
                int start = position;
                while (position < end && buffer[position] != '\n') position++;
                int count = position - start;
                if (line.length() + count > MAX_LINE) throw invalid();
                line.append(buffer, start, count);
                if (position < end) {
                    position++;
                    return finish();
                }
            }
        }

        private String finish() {
            int last = line.length() - 1;
            if (last >= 0 && line.charAt(last) == '\r') line.setLength(last);
            return line.toString();
        }
    }

    private void lockOperations() throws InterruptedIOException {
        try {
            operations.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    private static IOException invalid() {
        return new IOException(UiLanguage.text(R.string.ol_pack_invalid));
    }

    private static Set<String> names(JSONArray raw, int limit, boolean author) throws JSONException, IOException {
        if (raw.length() < 1 || raw.length() > limit) throw invalid();
        Set<String> result = new LinkedHashSet<>();
        for (int i = 0; i < raw.length(); i++) {
            String name = raw.getString(i);
            if (name.codePointCount(0, name.length()) > MAX_NAME) throw invalid();
            String normalized = author ? authorKey(name) : CatalogDb.normalize(name);
            if (!normalized.isEmpty()) result.add(normalized);
        }
        return result;
    }

    private static String authorKey(String name) {
        String key = CatalogDb.normalize(name);
        // INPX may use "surname first"; only reorder complete name tokens, never match just a surname.
        String[] tokens = key.split(" ");
        Arrays.sort(tokens);
        return String.join(" ", tokens);
    }

    private static final class Match {
        final String work;
        final long score, votes;

        Match(String work, long score, long votes) {
            this.work = work;
            this.score = score;
            this.votes = votes;
        }
    }

    static final class Projection {
        final long matched;
        final boolean completed;
        Projection(long matched, boolean completed) {
            this.matched = matched;
            this.completed = completed;
        }
    }

    // Serialize projection and installation independently of SQLiteOpenHelper's monitor.
    Projection applyTo(CatalogDb catalog, String sourceKey, BooleanSupplier allowed,
                       LongConsumer progress) throws IOException {
        lockOperations();
        try {
            return applyLocked(catalog, sourceKey, allowed, progress);
        } finally {
            operations.unlock();
        }
    }

    private Projection applyLocked(CatalogDb catalog, String sourceKey, BooleanSupplier allowed,
                                   LongConsumer progress) throws IOException {
        Snapshot snapshot = current();
        CatalogDb.OfflineRatingState state = catalog.offlineRatingState(sourceKey);
        if (snapshot == null || state == null || snapshot.token.equals(state.snapshot)) {
            return new Projection(0, true);
        }
        SQLiteDatabase db = getReadableDatabase();
        long lastId = 0, seen = 0, written = 0;
        long now = Math.max(1, System.currentTimeMillis());
        BookDetailsStore details = BookDetailsStore.get(context);
        while (allowed.getAsBoolean()) {
            TorrentRanges.checkInterrupted();
            List<CatalogDb.RankedRow> page = catalog.discoveryWindow(sourceKey, lastId + 1, PAGE_SIZE);
            if (page.isEmpty()) {
                TorrentRanges.checkInterrupted();
                if (!allowed.getAsBoolean()) return new Projection(written, false);
                return new Projection(written, catalog.finishOfflineRatings(sourceKey, state.revision, snapshot.token));
            }
            List<Match> matches = match(db, page);
            List<CatalogDb.Rating> scores = new ArrayList<>();
            for (int i = 0; i < page.size(); i++) {
                Inpx.Book book = page.get(i).book;
                Match result = matches.get(i);
                if (result == null || BookRatings.blockedReason(book, details.isbn(sourceKey, book)) != null) continue;
                scores.add(new CatalogDb.Rating(book.archive, book.file, 2.0 * result.score / result.votes,
                        result.votes, PROVIDER, URL + result.work, now));
            }
            if (!allowed.getAsBoolean()) break;
            int applied = catalog.saveOfflineRatings(sourceKey, state.revision, scores);
            if (applied < 0) break; // The source was replaced while scanning.
            written += applied;
            lastId = page.get(page.size() - 1).rowId;
            seen += page.size();
            progress.accept(seen);
        }
        return new Projection(written, false);
    }

    private static List<Match> match(SQLiteDatabase db, List<CatalogDb.RankedRow> page) {
        ArrayList<Match> found = new ArrayList<>(java.util.Collections.nCopies(page.size(), null));
        Set<Integer> ambiguous = new HashSet<>();
        ArrayList<String> args = new ArrayList<>(QUERY_PAIRS * 3);
        for (int index = 0; index < page.size(); index++) {
            Inpx.Book book = page.get(index).book;
            if (book.title.length() > MAX_NAME * 2) continue;
            String title = CatalogDb.normalize(book.title);
            if (title.isEmpty()) continue;
            Set<String> keys = new LinkedHashSet<>();
            for (String name : book.authors) {
                if (name.length() > MAX_NAME * 2) continue;
                String key = authorKey(name);
                if (!key.isEmpty()) keys.add(key);
                if (keys.size() >= MAX_AUTHORS) break;
            }
            for (String author : keys) {
                args.add(Integer.toString(index));
                args.add(title);
                args.add(author);
                if (args.size() == QUERY_PAIRS * 3) matches(db, args, found, ambiguous);
            }
        }
        matches(db, args, found, ambiguous);
        return found;
    }

    private static void matches(SQLiteDatabase db, List<String> args, List<Match> found, Set<Integer> ambiguous) {
        if (args.isEmpty()) return;
        StringBuilder sql = new StringBuilder("WITH q(i,t,a) AS (VALUES ");
        for (int i = 0; i < args.size(); i += 3) sql.append(i == 0 ? "(?,?,?)" : ",(?,?,?)");
        sql.append(") SELECT q.i,m.work,r.total,r.votes FROM q CROSS JOIN match m"
                + " CROSS JOIN rating r WHERE m.title=q.t AND m.author=q.a AND r.work=m.work");
        try (Cursor cursor = db.rawQuery(sql.toString(), args.toArray(new String[0]))) {
            while (cursor.moveToNext()) {
                int index = cursor.getInt(0);
                if (ambiguous.contains(index)) continue;
                String id = cursor.getString(1);
                Match old = found.get(index);
                if (old == null) {
                    found.set(index, new Match(id, cursor.getLong(2), cursor.getLong(3)));
                } else if (!id.equals(old.work)) {
                    found.set(index, null);
                    ambiguous.add(index);
                }
            }
        } finally {
            args.clear();
        }
    }
}
