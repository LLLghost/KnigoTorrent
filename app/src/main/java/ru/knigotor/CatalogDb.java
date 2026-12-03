package ru.knigotor;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import android.os.CancellationSignal;

import ru.knigotor.core.Inpx;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class CatalogDb extends SQLiteOpenHelper {
    public static final int ORDER_DEFAULT = 0;
    public static final int ORDER_TITLE = 1;
    public static final int ORDER_AUTHOR = 2;
    public static final int ORDER_RANDOM = 3;
    public static final int ORDER_RATING = 4;

    private static final String DATABASE_NAME = "book-catalog.db";
    private static final int DATABASE_VERSION = 4;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_QUERY_LENGTH = 256;
    private static final int MAX_QUERY_TOKENS = 16;
    private static final int MAX_INDIVIDUAL_EXCLUSIONS = 128;
    private static final long RATING_MAX_AGE = TimeUnit.DAYS.toMillis(30);
    private static final long NO_MATCH_MAX_AGE = TimeUnit.DAYS.toMillis(7);
    static final String LEGACY_UNMATCHED_RATING = "no-match-v2";
    static final String UNMATCHED_RATING = "no-match-v3";

    private static final String CREATE_SEARCH_INDEX =
            "CREATE VIRTUAL TABLE book_fts USING "
                    + "fts4(search_text, content='', tokenize=unicode61, prefix='2,4,6')";
    private static final String BOOK_COLUMNS =
            "b.title, b.author, b.series, b.genre, b.language, b.archive, b.file_name, b.size,"
                    + " b.series_number, b.raw_authors";
    private static final String RANKED_COLUMNS = BOOK_COLUMNS
            + ", b.id, b.title_key, b.author_sort, b.series_key, b.series_position, b.rating_score, b.rating_votes";
    private static final String SOURCE_MATCH =
            "EXISTS (SELECT 1 FROM catalog_source WHERE singleton = 1 AND source_key = ?)";
    private static final String SERIES_ORDER =
            "(b.series_position IS NULL), b.series_position, b.title_key, b.id";
    private static final String INSERT_AUTHOR =
            "INSERT OR IGNORE INTO book_author(book_id, author_key) VALUES (?, ?)";
    private static final String RATING_COLUMNS = "archive, file_name, score, votes, provider, url, checked_at";
    private static final String STORE_RATING = "INSERT OR REPLACE INTO book_rating(source_key, "
            + RATING_COLUMNS + ") SELECT ?, ?, ?, ?, ?, ?, ?, ?"
            + " WHERE NOT EXISTS (SELECT 1 FROM book_rating WHERE source_key = ? AND archive = ?"
            + " AND file_name = ? AND (checked_at > ? OR (score IS NOT NULL AND provider = '"
            + OpenLibraryRatings.PROVIDER + "' AND ? = 1)))";
    private static final String STORE_OFFLINE_RATING = "INSERT OR REPLACE INTO book_rating(source_key, "
            + RATING_COLUMNS + ") SELECT ?, ?, ?, ?, ?, ?, ?, ?"
            + " WHERE NOT EXISTS (SELECT 1 FROM book_rating WHERE source_key = ? AND archive = ?"
            + " AND file_name = ? AND (checked_at > ? OR (score IS NOT NULL AND provider != '"
            + OpenLibraryRatings.PROVIDER + "') OR provider IN ('edition','collection') OR ? = 1))";
    private static final String UPDATE_RATING =
            "UPDATE books SET rating_score = ?, rating_votes = ? WHERE archive = ? AND file_name = ?";

    public static final class Rating {
        public final String archive;
        public final String file;
        public final Double score;
        public final long votes;
        public final String provider;
        public final String url;
        public final long checkedAt;

        public Rating(String archive, String file, Double score, long votes, String provider,
                      String url, long checkedAt) {
            if (archive == null || file == null || file.isEmpty() || checkedAt <= 0) {
                throw new IllegalArgumentException("Нужны файл книги и время проверки оценки");
            }
            if (score != null && (!Double.isFinite(score) || score < 0 || score > 10)) {
                throw new IllegalArgumentException("Оценка должна быть от 0 до 10");
            }
            this.archive = archive;
            this.file = file;
            this.score = score;
            this.votes = score == null ? 0 : Math.max(0L, votes);
            this.provider = orEmpty(provider);
            this.url = orEmpty(url);
            this.checkedAt = checkedAt;
        }
    }

    public CatalogDb(Context context) {
        this(context, DATABASE_NAME);
    }

    CatalogDb(Context context, String database) {
        super(context.getApplicationContext(), database, null, DATABASE_VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE books (id INTEGER PRIMARY KEY, title TEXT NOT NULL,"
                + " author TEXT NOT NULL, series TEXT NOT NULL, genre TEXT NOT NULL,"
                + " language TEXT NOT NULL, archive TEXT NOT NULL, file_name TEXT NOT NULL,"
                + " size INTEGER NOT NULL)");
        db.execSQL(CREATE_SEARCH_INDEX);
        db.execSQL("CREATE TABLE catalog_source (singleton INTEGER PRIMARY KEY CHECK (singleton = 1),"
                + " source_key TEXT NOT NULL, book_count INTEGER NOT NULL)");
        createMetadataSchema(db);
        createMetadataIndexes(db);
        createRatingsSchema(db);
        createOfflineRatingSchema(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        int version = oldVersion;
        if (version == 1 && newVersion >= 2) {
            createMetadataSchema(db);
            populateLegacyMetadata(db);
            createMetadataIndexes(db);
            version = 2;
        }
        if (version == 2 && newVersion >= 3) {
            createRatingsSchema(db);
            version = 3;
        }
        if (version == 3 && newVersion >= 4) {
            createOfflineRatingSchema(db);
            version = 4;
        }
        if (version != newVersion) {
            throw new IllegalStateException(
                    "Неизвестная версия каталога: " + oldVersion + " → " + newVersion);
        }
    }

    private static void createOfflineRatingSchema(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE catalog_source ADD COLUMN catalog_revision INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE catalog_source ADD COLUMN ol_snapshot TEXT NOT NULL DEFAULT ''");
    }

    private static void createRatingsSchema(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE books ADD COLUMN rating_score REAL");
        db.execSQL("ALTER TABLE books ADD COLUMN rating_votes INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE TABLE book_rating (source_key TEXT NOT NULL, archive TEXT NOT NULL,"
                + " file_name TEXT NOT NULL, score REAL CHECK(score >= 0 AND score <= 10),"
                + " votes INTEGER NOT NULL CHECK(votes >= 0), provider TEXT NOT NULL, url TEXT NOT NULL,"
                + " checked_at INTEGER NOT NULL CHECK(checked_at > 0),"
                + " PRIMARY KEY(source_key, archive, file_name)) WITHOUT ROWID");
        db.execSQL("CREATE INDEX books_by_rating ON books(rating_score DESC, rating_votes DESC, title_key)");
    }

    private static void createMetadataSchema(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE books ADD COLUMN series_number TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE books ADD COLUMN series_position REAL");
        db.execSQL("ALTER TABLE books ADD COLUMN raw_authors TEXT");
        db.execSQL("ALTER TABLE books ADD COLUMN title_key TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE books ADD COLUMN author_sort TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE books ADD COLUMN series_key TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE books ADD COLUMN language_key TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE books ADD COLUMN genre_keys TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE catalog_source ADD COLUMN metadata_ready INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE TABLE book_author (book_id INTEGER NOT NULL, author_key TEXT NOT NULL,"
                + " PRIMARY KEY(book_id, author_key)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE catalog_filter (kind TEXT NOT NULL, code TEXT NOT NULL,"
                + " PRIMARY KEY(kind, code)) WITHOUT ROWID");
    }

    private static void createMetadataIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX books_locator ON books(archive, file_name)");
        db.execSQL("CREATE INDEX books_by_title ON books(title_key)");
        db.execSQL("CREATE INDEX books_by_author ON books(author_sort, title_key)");
        db.execSQL("CREATE INDEX books_by_series ON books(series_key)");
        db.execSQL("CREATE INDEX book_author_lookup ON book_author(author_key, book_id)");
    }

    private static void populateLegacyMetadata(SQLiteDatabase db) {
        Set<String> languages = new LinkedHashSet<>();
        Set<String> genres = new LinkedHashSet<>();
        try (SQLiteStatement bookUpdate = db.compileStatement(
                "UPDATE books SET title_key = ?, author_sort = ?, series_key = ?, language_key = ?,"
                        + " genre_keys = ? WHERE id = ?");
             SQLiteStatement authorInsert = db.compileStatement(INSERT_AUTHOR)) {
            long lastId = 0;
            boolean more = true;
            while (more) {
                long previousId = lastId;
                try (Cursor rows = db.rawQuery("SELECT id, title, author, series, language, genre"
                        + " FROM books WHERE id > ? ORDER BY id LIMIT 512",
                        new String[]{Long.toString(lastId)})) {
                    while (rows.moveToNext()) {
                        lastId = rows.getLong(0);
                        Set<String> authors = authorKeys(Inpx.authorsFromLabel(rows.getString(2)));
                        bindKeys(bookUpdate, 1, rows.getString(1), rows.getString(3), rows.getString(4),
                                rows.getString(5), authors, languages, genres);
                        bookUpdate.bindLong(6, lastId);
                        bookUpdate.executeUpdateDelete();
                        insertAuthors(authorInsert, lastId, authors);
                    }
                }
                more = previousId != lastId;
            }
        }
        insertFilters(db, languages, genres);
    }

    public boolean hasCatalog(String sourceKey) {
        return sourceKey != null && sourceKey.equals(sourceKey());
    }

    public String sourceKey() {
        return catalogKey(getReadableDatabase());
    }

    private static String catalogKey(SQLiteDatabase db) {
        try (Cursor cursor = db.rawQuery(
                "SELECT source_key FROM catalog_source WHERE singleton = 1", null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    public long count() {
        return readCount(null);
    }

    public long count(String sourceKey) {
        return sourceKey == null ? 0L : readCount(sourceKey);
    }

    private long readCount(String sourceKey) {
        String sql = "SELECT book_count FROM catalog_source WHERE singleton = 1";
        String[] args = null;
        if (sourceKey != null) {
            sql += " AND source_key = ?";
            args = new String[]{sourceKey};
        }
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, args)) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0L;
        }
    }

    public boolean needsMetadataBackfill(String sourceKey) {
        return sourceKey != null && legacyCount(getReadableDatabase(), sourceKey) > 0;
    }

    private static long legacyCount(SQLiteDatabase db, String sourceKey) {
        try (Cursor cursor = db.rawQuery("SELECT book_count FROM catalog_source WHERE"
                + " singleton = 1 AND source_key = ? AND metadata_ready = 0",
                new String[]{sourceKey})) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0L;
        }
    }

    public long backfillMetadata(String sourceKey, File inpx) throws IOException {
        requireSourceKey(sourceKey);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            long expected = legacyCount(db, sourceKey);
            if (expected == 0) return 0;
            long[] matched = {0};
            // Match against the original archive, entry and visible metadata, not record order.
            // A manually supplied INPX may differ from the one built into a torrent.
            try (SQLiteStatement update = db.compileStatement(
                    "UPDATE books SET series_number = ?, series_position = ?, raw_authors = ?"
                            + " WHERE archive = ? AND file_name = ? AND title = ? AND author = ?"
                            + " AND series = ? AND raw_authors IS NULL")) {
                Inpx.parse(inpx, book -> {
                    bindSourceMetadata(update, 1, book);
                    update.bindString(4, book.archive);
                    update.bindString(5, book.file);
                    update.bindString(6, book.title);
                    update.bindString(7, book.author);
                    update.bindString(8, book.series);
                    matched[0] += update.executeUpdateDelete();
                });
            }
            ensureNotInterrupted();
            if (matched[0] != expected) {
                throw new IOException("Этот INPX не совпадает с сохранённым каталогом.");
            }
            db.execSQL("UPDATE catalog_source SET metadata_ready = 1 WHERE singleton = 1 AND source_key = ?",
                    new Object[]{sourceKey});
            db.setTransactionSuccessful();
            return matched[0];
        } finally {
            db.endTransaction();
        }
    }

    public long replaceCatalog(String sourceKey, File inpx) throws IOException {
        return replaceCatalog(sourceKey, inpx, Collections.emptyList());
    }

    long replaceCatalog(String sourceKey, File inpx, Iterable<Inpx.Book> direct) throws IOException {
        return replaceCatalog(sourceKey, sink -> {
            long count = Inpx.parse(inpx, sink);
            for (Inpx.Book record : direct) {
                sink.accept(record);
                count++;
            }
            return count;
        });
    }

    long replaceDirect(String sourceKey, Iterable<Inpx.Book> records) throws IOException {
        return replaceCatalog(sourceKey, sink -> {
            long count = 0;
            for (Inpx.Book record : records) {
                sink.accept(record);
                count++;
            }
            return count;
        });
    }

    private interface Records {
        long read(Inpx.BookConsumer sink) throws IOException;
    }

    private long replaceCatalog(String sourceKey, Records records) throws IOException {
        requireSourceKey(sourceKey);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            db.execSQL("DELETE FROM book_author");
            db.execSQL("DELETE FROM catalog_filter");
            db.execSQL("DELETE FROM books");
            // An FTS4 contentless index can be rebuilt, but its individual rows cannot be deleted.
            db.execSQL("DROP TABLE book_fts");
            db.execSQL(CREATE_SEARCH_INDEX);

            Set<String> languages = new LinkedHashSet<>();
            Set<String> genres = new LinkedHashSet<>();
            long count;
            try (SQLiteStatement bookInsert = db.compileStatement(
                    "INSERT INTO books(title, author, series, genre, language, archive, file_name,"
                            + " size, series_number, series_position, raw_authors, title_key,"
                            + " author_sort, series_key, language_key, genre_keys)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                 SQLiteStatement searchInsert = db.compileStatement(
                         "INSERT INTO book_fts(docid, search_text) VALUES (?, ?)");
                 SQLiteStatement authorInsert = db.compileStatement(INSERT_AUTHOR)) {
                count = records.read(book -> insertBook(bookInsert, searchInsert, authorInsert,
                        book, languages, genres));
            }
            ensureNotInterrupted();
            if (count == 0) {
                throw new IOException("В INPX нет доступных книг");
            }
            insertFilters(db, languages, genres);
            db.execSQL("INSERT OR REPLACE INTO catalog_source(singleton, source_key, book_count, metadata_ready,"
                    + " catalog_revision, ol_snapshot) VALUES (1, ?, ?, 1,"
                    + " COALESCE((SELECT catalog_revision + 1 FROM catalog_source WHERE singleton = 1), 1), '')",
                    new Object[]{sourceKey, count});
            restoreRatings(db, sourceKey);
            db.setTransactionSuccessful();
            return count;
        } finally {
            db.endTransaction();
        }
    }

    private static void requireSourceKey(String sourceKey) {
        if (sourceKey == null || sourceKey.isEmpty()) {
            throw new IllegalArgumentException("Требуется идентификатор раздачи");
        }
    }

    public Rating rating(String sourceKey, Inpx.Book book) {
        if (sourceKey == null || book == null) return null;
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT " + RATING_COLUMNS
                        + " FROM book_rating WHERE source_key = ? AND archive = ? AND file_name = ?",
                new String[]{sourceKey, book.archive, book.file})) {
            return cursor.moveToFirst() ? readRating(cursor) : null;
        }
    }

    public long ratedCount(String sourceKey) {
        if (sourceKey == null) return 0;
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT count(*) FROM books WHERE rating_score IS NOT NULL AND " + SOURCE_MATCH,
                new String[]{sourceKey})) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0;
        }
    }

    public static String ratingKey(Inpx.Book book) {
        return ratingKey(book.archive, book.file);
    }

    private static String ratingKey(String archive, String file) {
        return archive + '\0' + file;
    }

    public Map<String, Rating> ratingsFor(String sourceKey, List<Inpx.Book> books) {
        if (sourceKey == null || books.isEmpty()) return Collections.emptyMap();
        Map<String, Rating> result = new LinkedHashMap<>();
        for (int start = 0; start < books.size(); start += MAX_PAGE_SIZE) {
            int end = Math.min(books.size(), start + MAX_PAGE_SIZE);
            List<String> args = new ArrayList<>(1 + (end - start) * 2);
            args.add(sourceKey);
            StringBuilder sql = new StringBuilder("SELECT ").append(RATING_COLUMNS)
                    .append(" FROM book_rating WHERE source_key = ? AND (");
            for (int index = start; index < end; index++) {
                if (index > start) sql.append(" OR ");
                sql.append("(archive = ? AND file_name = ?)");
                Inpx.Book book = books.get(index);
                args.add(book.archive);
                args.add(book.file);
            }
            sql.append(')');
            try (Cursor cursor = getReadableDatabase().rawQuery(sql.toString(), args.toArray(new String[0]))) {
                while (cursor.moveToNext()) {
                    Rating rating = readRating(cursor);
                    result.put(ratingKey(rating.archive, rating.file), rating);
                }
            }
        }
        return result;
    }

    public int saveRating(String sourceKey, Rating rating) {
        return saveRatings(sourceKey, Collections.singletonList(rating));
    }

    public int saveRatings(String sourceKey, Iterable<Rating> ratings) {
        requireSourceKey(sourceKey);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try (SQLiteStatement save = db.compileStatement(STORE_RATING);
             SQLiteStatement update = db.compileStatement(UPDATE_RATING)) {
            boolean current = sourceKey.equals(catalogKey(db));
            int updated = 0;
            for (Rating rating : ratings) {
                if (storeRating(save, sourceKey, rating)) {
                    updated++;
                    if (current) projectRating(update, rating);
                }
            }
            db.setTransactionSuccessful();
            return updated;
        } finally {
            db.endTransaction();
        }
    }

    static final class OfflineRatingState {
        final long revision;
        final String snapshot;

        OfflineRatingState(long revision, String snapshot) {
            this.revision = revision;
            this.snapshot = snapshot;
        }
    }

    OfflineRatingState offlineRatingState(String sourceKey) {
        return offlineRatingState(getReadableDatabase(), sourceKey);
    }

    private static OfflineRatingState offlineRatingState(SQLiteDatabase db, String sourceKey) {
        try (Cursor cursor = db.rawQuery("SELECT catalog_revision, ol_snapshot FROM catalog_source"
                + " WHERE singleton = 1 AND source_key = ?", new String[]{sourceKey})) {
            return cursor.moveToFirst() ? new OfflineRatingState(cursor.getLong(0), cursor.getString(1)) : null;
        }
    }

    boolean finishOfflineRatings(String sourceKey, long revision, String snapshot) {
        try (SQLiteStatement finish = getWritableDatabase().compileStatement(
                "UPDATE catalog_source SET ol_snapshot = ? WHERE singleton = 1 AND source_key = ?"
                        + " AND catalog_revision = ?")) {
            finish.bindString(1, snapshot);
            finish.bindString(2, sourceKey);
            finish.bindLong(3, revision);
            return finish.executeUpdateDelete() == 1;
        }
    }

    int saveOfflineRatings(String sourceKey, long revision, List<Rating> ratings) {
        if (ratings.isEmpty()) {
            OfflineRatingState state = offlineRatingState(sourceKey);
            return state != null && state.revision == revision ? 0 : -1;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try (SQLiteStatement save = db.compileStatement(STORE_OFFLINE_RATING);
             SQLiteStatement update = db.compileStatement(UPDATE_RATING)) {
            OfflineRatingState state = offlineRatingState(db, sourceKey);
            if (state == null || state.revision != revision) return -1;
            int changed = 0;
            for (Rating rating : ratings) {
                if (storeRating(save, sourceKey, rating)) {
                    projectRating(update, rating);
                    changed++;
                }
            }
            db.setTransactionSuccessful();
            return changed;
        } finally {
            db.endTransaction();
        }
    }

    private static boolean storeRating(SQLiteStatement save, String sourceKey, Rating rating) {
        save.bindString(1, sourceKey);
        save.bindString(2, rating.archive);
        save.bindString(3, rating.file);
        if (rating.score == null) save.bindNull(4);
        else save.bindDouble(4, rating.score);
        save.bindLong(5, rating.votes);
        save.bindString(6, rating.provider);
        save.bindString(7, rating.url);
        save.bindLong(8, rating.checkedAt);
        save.bindString(9, sourceKey);
        save.bindString(10, rating.archive);
        save.bindString(11, rating.file);
        save.bindLong(12, rating.checkedAt);
        save.bindLong(13, rating.score == null ? 1 : 0);
        return save.executeUpdateDelete() != 0;
    }

    private static Rating readRating(Cursor cursor) {
        return new Rating(cursor.getString(0), cursor.getString(1),
                cursor.isNull(2) ? null : cursor.getDouble(2), cursor.getLong(3),
                cursor.getString(4), cursor.getString(5), cursor.getLong(6));
    }

    private static void projectRating(SQLiteStatement update, Rating rating) {
        if (rating.score == null) update.bindNull(1);
        else update.bindDouble(1, rating.score);
        update.bindLong(2, rating.votes);
        update.bindString(3, rating.archive);
        update.bindString(4, rating.file);
        update.executeUpdateDelete();
    }

    private static void restoreRatings(SQLiteDatabase db, String sourceKey) throws InterruptedIOException {
        try (Cursor cursor = db.rawQuery("SELECT " + RATING_COLUMNS
                        + " FROM book_rating WHERE source_key = ? AND score IS NOT NULL", new String[]{sourceKey});
             SQLiteStatement update = db.compileStatement(UPDATE_RATING)) {
            while (cursor.moveToNext()) {
                ensureNotInterrupted();
                projectRating(update, readRating(cursor));
            }
        }
    }

    private static void insertBook(SQLiteStatement bookInsert, SQLiteStatement searchInsert,
                                   SQLiteStatement authorInsert, Inpx.Book book,
                                   Set<String> languages, Set<String> genres)
            throws InterruptedIOException {
        ensureNotInterrupted();
        String title = orEmpty(book.title);
        String author = orEmpty(book.author);
        String series = orEmpty(book.series);
        String genre = orEmpty(book.genre);
        String language = orEmpty(book.language);
        Set<String> authors = authorKeys(book.authors);

        bookInsert.bindString(1, title);
        bookInsert.bindString(2, author);
        bookInsert.bindString(3, series);
        bookInsert.bindString(4, genre);
        bookInsert.bindString(5, language);
        bookInsert.bindString(6, orEmpty(book.archive));
        bookInsert.bindString(7, orEmpty(book.file));
        bookInsert.bindLong(8, book.size);
        bindSourceMetadata(bookInsert, 9, book);
        bindKeys(bookInsert, 12, title, series, language, genre, authors, languages, genres);
        long id = bookInsert.executeInsert();

        searchInsert.bindLong(1, id);
        searchInsert.bindString(2, normalize(title + " " + author + " " + series));
        searchInsert.execute();
        insertAuthors(authorInsert, id, authors);
    }

    private static void bindSourceMetadata(SQLiteStatement statement, int column, Inpx.Book book) {
        statement.bindString(column, book.seriesNumber);
        BigDecimal position = book.seriesPosition;
        if (position == null) statement.bindNull(column + 1);
        else statement.bindDouble(column + 1, position.doubleValue());
        if (book.rawAuthors == null) statement.bindNull(column + 2);
        else statement.bindString(column + 2, book.rawAuthors);
    }

    private static void bindKeys(SQLiteStatement statement, int column, String title, String series,
                                 String language, String genre, Set<String> authors,
                                 Set<String> languages, Set<String> genres) {
        String languageKey = languageCode(language);
        if (!languageKey.isEmpty()) languages.add(languageKey);
        statement.bindString(column, normalize(title));
        statement.bindString(column + 1, authors.isEmpty() ? "\uffff" : authors.iterator().next());
        statement.bindString(column + 2, normalize(series));
        statement.bindString(column + 3, languageKey);
        statement.bindString(column + 4, genreKeys(genre, genres));
    }

    private static Set<String> authorKeys(List<String> authors) {
        Set<String> keys = new LinkedHashSet<>();
        for (String author : authors) {
            String key = normalize(author);
            if (!key.isEmpty()) keys.add(key);
        }
        return keys;
    }

    private static void insertAuthors(SQLiteStatement statement, long bookId, Set<String> authors) {
        statement.bindLong(1, bookId);
        for (String author : authors) {
            statement.bindString(2, author);
            statement.execute();
        }
    }

    private static String genreKeys(String genre, Set<String> genres) {
        if (genre.isEmpty()) return "";
        StringBuilder result = new StringBuilder(":");
        for (String part : genre.split(":")) {
            String code = filterCode(part);
            if (!code.isEmpty() && code.indexOf(':') < 0) {
                genres.add(code);
                result.append(code).append(':');
            }
        }
        return result.length() == 1 ? "" : result.toString();
    }

    private static String languageCode(String language) {
        return filterCode(language).replace('_', '-');
    }

    static String filterCode(String code) {
        return Normalizer.normalize(orEmpty(code), Normalizer.Form.NFKC)
                .trim().toLowerCase(Locale.ROOT);
    }

    private static void insertFilters(SQLiteDatabase db, Set<String> languages, Set<String> genres) {
        try (SQLiteStatement statement = db.compileStatement(
                "INSERT INTO catalog_filter(kind, code) VALUES (?, ?)")) {
            insertFilterKind(statement, "language", languages);
            insertFilterKind(statement, "genre", genres);
        }
    }

    private static void insertFilterKind(SQLiteStatement statement, String kind, Set<String> codes) {
        statement.bindString(1, kind);
        for (String code : codes) {
            statement.bindString(2, code);
            statement.execute();
        }
    }

    private static void ensureNotInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Импорт каталога прерван");
        }
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    public List<String> languages(String sourceKey) {
        return choices(sourceKey, "language");
    }

    public List<String> genres(String sourceKey) {
        return choices(sourceKey, "genre");
    }

    private List<String> choices(String sourceKey, String kind) {
        if (sourceKey == null) return Collections.emptyList();
        List<String> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT code FROM catalog_filter WHERE kind = ? AND " + SOURCE_MATCH + " ORDER BY code",
                new String[]{kind, sourceKey})) {
            while (cursor.moveToNext()) result.add(cursor.getString(0));
        }
        return result;
    }

    public List<Inpx.Book> search(String query, int limit, int offset) {
        return findInternal(null, query, null, null, null, Collections.emptySet(),
                ORDER_DEFAULT, 0, limit, offset, false);
    }

    public List<Inpx.Book> search(String sourceKey, String query, int limit, int offset) {
        return find(sourceKey, query, null, null, null, ORDER_DEFAULT, limit, offset);
    }

    public List<Inpx.Book> booksByAuthor(String sourceKey, String author, int limit, int offset) {
        return booksByAuthor(sourceKey, author, null, limit, offset);
    }

    public List<Inpx.Book> booksByAuthor(
            String sourceKey, String author, String query, int limit, int offset) {
        if (normalize(orEmpty(author)).isEmpty()) return Collections.emptyList();
        return find(sourceKey, query, author, null, null, ORDER_DEFAULT, limit, offset);
    }

    public List<Inpx.Book> find(String sourceKey, String query, String author, String language,
                               String genre, int order, int limit, int offset) {
        return find(sourceKey, query, author, language, genre, Collections.emptySet(), order, limit, offset);
    }

    public List<Inpx.Book> find(String sourceKey, String query, String author, String language,
                               String genre, Set<String> excludedGenres, int order, int limit, int offset) {
        return find(sourceKey, query, author, language, genre, excludedGenres, order, 0, limit, offset);
    }

    List<Inpx.Book> find(String sourceKey, String query, String author, String language,
                         String genre, Set<String> excludedGenres, int order, int media, int limit, int offset) {
        if (sourceKey == null) return Collections.emptyList();
        return findInternal(sourceKey, query, author, language, genre, excludedGenres, order, media, limit, offset, false);
    }

    public List<Inpx.Book> unrated(String sourceKey, String query, String author, String language,
                                  String genre, Set<String> excludedGenres, int limit) {
        return unrated(sourceKey, query, author, language, genre, excludedGenres, 0, limit);
    }

    List<Inpx.Book> unrated(String sourceKey, String query, String author, String language,
                            String genre, Set<String> excludedGenres, int media, int limit) {
        if (sourceKey == null) return Collections.emptyList();
        return findInternal(sourceKey, query, author, language, genre, excludedGenres, ORDER_DEFAULT,
                media, limit, 0, true);
    }

    private List<Inpx.Book> findInternal(String sourceKey, String query, String author, String language,
                                        String genre, Set<String> excludedGenres, int order, int media,
                                        int limit, int offset, boolean uncheckedOnly) {
        if (limit <= 0 || offset < 0) return Collections.emptyList();
        FindSql request = filteredQuery(BOOK_COLUMNS, sourceKey, query, author, language, genre,
                excludedGenres, media, uncheckedOnly);
        if (request == null) return Collections.emptyList();
        appendOrder(request, order);
        return readBooks(request.sql, request.args, limit, offset);
    }

    static final class RankedRow {
        final Inpx.Book book;
        final long rowId;
        final String titleKey;
        final String authorKey;
        final String seriesKey;
        final Double seriesPosition;
        final Double ratingScore;
        final long ratingVotes;

        RankedRow(Cursor cursor) {
            book = readBook(cursor);
            rowId = cursor.getLong(10);
            titleKey = cursor.getString(11);
            authorKey = cursor.getString(12);
            seriesKey = cursor.getString(13);
            seriesPosition = cursor.isNull(14) ? null : cursor.getDouble(14);
            ratingScore = cursor.isNull(15) ? null : cursor.getDouble(15);
            ratingVotes = cursor.getLong(16);
        }
    }

    List<RankedRow> rankedRows(String sourceKey, CatalogSearch.Query query, int limit, int offset) {
        return rankedRows(sourceKey, query, limit, offset, null);
    }

    List<RankedRow> rankedRows(String sourceKey, CatalogSearch.Query query, int limit, int offset,
                              CancellationSignal cancellation) {
        if (sourceKey == null || limit <= 0 || offset < 0) return Collections.emptyList();
        FindSql request = filteredQuery(RANKED_COLUMNS, sourceKey, query.text, query.author,
                query.language, query.genre, query.excluded, query.media, false);
        if (request == null) return Collections.emptyList();
        appendOrder(request, query.order);
        return readRankedRows(request.sql, request.args, limit, offset, cancellation);
    }

    List<RankedRow> ratingCandidates(String sourceKey, long afterId, int limit) {
        if (sourceKey == null || afterId < 0 || limit <= 0) return Collections.emptyList();
        FindSql request = filteredQuery(RANKED_COLUMNS, sourceKey, "", "", "", "", null, 0, true);
        request.sql.append(" AND b.id > ? ORDER BY b.id");
        request.args.add(Long.toString(afterId));
        return readRankedRows(request.sql, request.args, limit, 0);
    }

    List<RankedRow> discoveryRatedRows(String sourceKey, int media, Set<String> excludedGenres,
                                      double minimumScore, int limit) {
        if (sourceKey == null || limit <= 0) return Collections.emptyList();
        FindSql request = filteredQuery(RANKED_COLUMNS, sourceKey, "", "", "", "",
                excludedGenres, media, false);
        request.sql.append(" AND b.rating_score >= ? AND b.rating_votes > 0");
        request.args.add(Double.toString(minimumScore));
        appendOrder(request, ORDER_RATING);
        return readRankedRows(request.sql, request.args, limit, 0);
    }

    List<RankedRow> collectionTitleRows(String sourceKey, List<String> normalizedTitles,
                                        int media, Set<String> excludedGenres) {
        if (normalizedTitles.isEmpty() || normalizedTitles.size() > 100) return Collections.emptyList();
        FindSql request = filteredQuery(RANKED_COLUMNS, sourceKey, "", "", "", "", excludedGenres, media, false);
        request.sql.append(" AND b.title_key IN (");
        for (int i = 0; i < normalizedTitles.size(); i++) {
            if (i != 0) request.sql.append(',');
            request.sql.append('?');
            request.args.add(normalizedTitles.get(i));
        }
        request.sql.append(") ORDER BY b.title_key, b.id");
        return readRankedRows(request.sql, request.args, 200, 0);
    }

    List<RankedRow> discoveryWindow(String sourceKey, long firstId, int limit) {
        if (sourceKey == null || firstId < 1 || limit <= 0) return Collections.emptyList();
        StringBuilder sql = new StringBuilder("SELECT ").append(RANKED_COLUMNS)
                .append(" FROM books b WHERE b.id >= ? AND ").append(SOURCE_MATCH).append(" ORDER BY b.id");
        List<String> args = new ArrayList<>();
        args.add(Long.toString(firstId));
        args.add(sourceKey);
        return readRankedRows(sql, args, limit, 0);
    }

    List<RankedRow> titleRows(String sourceKey, String prefix, String previousTitle,
                              long previousId, int limit, CatalogSearch.Query filters,
                              CancellationSignal cancellation) {
        if (sourceKey == null || prefix.isEmpty() || limit <= 0) return Collections.emptyList();
        FindSql request = filteredQuery(RANKED_COLUMNS, sourceKey, "", filters == null ? null : filters.author,
                filters == null ? null : filters.language, filters == null ? null : filters.genre,
                filters == null ? null : filters.excluded, filters == null ? 0 : filters.media, false);
        if (request == null) return Collections.emptyList();
        StringBuilder sql = request.sql.append(" AND b.title_key >= ? AND b.title_key < ?");
        List<String> args = request.args;
        args.add(previousTitle == null ? prefix : previousTitle);
        // Normalized titles contain only letters, digits and spaces. A higher ASCII delimiter
        // closes the index range just after the exact title and its space-delimited suffixes.
        args.add(prefix + "!");
        if (previousTitle != null) {
            sql.append(" AND (b.title_key > ? OR b.id > ?)");
            args.add(previousTitle);
            args.add(Long.toString(previousId));
        }
        sql.append(" ORDER BY b.title_key, b.id");
        return readRankedRows(sql, args, limit, 0, cancellation);
    }

    private List<RankedRow> readRankedRows(StringBuilder sql, List<String> args, int limit, int offset) {
        return readRankedRows(sql, args, limit, offset, null);
    }

    private List<RankedRow> readRankedRows(StringBuilder sql, List<String> args, int limit, int offset,
                                          CancellationSignal cancellation) {
        int size = appendPage(sql, args, limit, offset);
        List<RankedRow> result = new ArrayList<>(size);
        try (Cursor cursor = getReadableDatabase().rawQuery(sql.toString(), args.toArray(new String[0]), cancellation)) {
            while (cursor.moveToNext()) result.add(new RankedRow(cursor));
        }
        return result;
    }

    long matchingCount(String sourceKey, CatalogSearch.Query query) {
        if (sourceKey == null) return 0;
        FindSql request = filteredQuery("COUNT(*)", sourceKey, query.text, query.author,
                query.language, query.genre, query.excluded, query.media, false);
        if (request == null) return 0;
        try (Cursor cursor = getReadableDatabase().rawQuery(request.sql.toString(),
                request.args.toArray(new String[0]))) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0;
        }
    }

    private static final class FindSql {
        final StringBuilder sql;
        final List<String> args;
        final String canonicalQuery;
        final String authorKey;
        final boolean textSearch;

        FindSql(StringBuilder sql, List<String> args, String canonicalQuery,
                String authorKey, boolean textSearch) {
            this.sql = sql;
            this.args = args;
            this.canonicalQuery = canonicalQuery;
            this.authorKey = authorKey;
            this.textSearch = textSearch;
        }
    }

    private static FindSql filteredQuery(String columns, String sourceKey, String query,
                                         String author, String language, String genre,
                                         Set<String> excludedGenres, int media, boolean uncheckedOnly) {
        String canonicalQuery = normalizedQuery(query);
        boolean textSearch = !orEmpty(query).trim().isEmpty();
        if (textSearch && canonicalQuery.isEmpty()) return null;
        String authorKey = normalize(orEmpty(author));
        String languageKey = languageCode(language);
        String genreKey = filterCode(genre);
        if (genreKey.indexOf(':') >= 0) return null;

        List<String> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT ").append(columns).append(" FROM ");
        if (textSearch) sql.append("book_fts JOIN books b ON b.id = book_fts.docid");
        else sql.append("books b");
        if (!authorKey.isEmpty()) sql.append(" JOIN book_author a ON a.book_id = b.id");
        sql.append(" WHERE 1 = 1");
        if (textSearch) {
            sql.append(" AND book_fts MATCH ?");
            args.add(prefixQuery(canonicalQuery));
        }
        if (!authorKey.isEmpty()) {
            sql.append(" AND a.author_key = ?");
            args.add(authorKey);
        }
        if (!languageKey.isEmpty()) {
            sql.append(" AND b.language_key = ?");
            args.add(languageKey);
        }
        if (!genreKey.isEmpty()) {
            sql.append(" AND instr(b.genre_keys, ?) > 0");
            args.add(":" + genreKey + ":");
        }
        appendExclusions(sql, args, excludedGenres);
        if (media != 0) {
            sql.append(media == 1 ? " AND NOT (" : " AND (");
            for (int n = 0; n < BookMedia.AUDIO_EXTENSIONS.length; n++) {
                if (n > 0) sql.append(" OR ");
                sql.append("lower(b.file_name) GLOB ?");
                args.add("*." + BookMedia.AUDIO_EXTENSIONS[n]);
            }
            sql.append(')');
        }
        if (sourceKey != null) {
            sql.append(" AND ").append(SOURCE_MATCH);
            args.add(sourceKey);
        }
        if (uncheckedOnly) {
            long now = System.currentTimeMillis();
            sql.append(" AND NOT EXISTS (SELECT 1 FROM book_rating r WHERE r.source_key = ?")
                    .append(" AND r.archive = b.archive AND r.file_name = b.file_name")
                    .append(" AND (r.score IS NOT NULL OR r.provider NOT IN ('', ?))")
                    .append(" AND (r.provider = '").append(OpenLibraryRatings.PROVIDER)
                    .append("' OR r.checked_at >= CASE WHEN r.score IS NULL THEN ? ELSE ? END))");
            args.add(sourceKey);
            args.add(LEGACY_UNMATCHED_RATING);
            args.add(Long.toString(now - NO_MATCH_MAX_AGE));
            args.add(Long.toString(now - RATING_MAX_AGE));
        }
        return new FindSql(sql, args, canonicalQuery, authorKey, textSearch);
    }

    private static void appendOrder(FindSql request, int order) {
        StringBuilder sql = request.sql;
        List<String> args = request.args;
        String canonicalQuery = request.canonicalQuery;
        boolean exactTitleFirst = request.textSearch
                && canonicalQuery.codePointCount(0, canonicalQuery.length()) >= 2;
        sql.append(" ORDER BY ");
        if (order == ORDER_RANDOM) {
            sql.append("random()");
        } else if (order == ORDER_TITLE) {
            sql.append("b.title_key, b.id");
        } else if (order == ORDER_AUTHOR) {
            sql.append("b.author_sort, b.title_key, b.id");
        } else if (order == ORDER_RATING) {
            sql.append("b.rating_score DESC, b.rating_votes DESC, ");
            if (exactTitleFirst) {
                sql.append("(b.title_key <> ?), ");
                args.add(canonicalQuery);
            }
            sql.append("b.title_key, b.id");
        } else if (!request.authorKey.isEmpty()) {
            sql.append("(b.series_key = ''), b.series_key, ").append(SERIES_ORDER);
        } else if (exactTitleFirst) {
            sql.append("(b.title_key <> ?), book_fts.docid");
            args.add(canonicalQuery);
        } else {
            sql.append(request.textSearch ? "book_fts.docid" : "b.id");
        }
    }

    private static void appendExclusions(StringBuilder sql, List<String> args, Set<String> excludedGenres) {
        if (excludedGenres == null || excludedGenres.isEmpty()) return;
        Set<String> keys = new LinkedHashSet<>();
        for (String label : excludedGenres) {
            String code = filterCode(label);
            if (!code.isEmpty() && code.indexOf(':') < 0) keys.add(code);
        }
        if (keys.size() <= MAX_INDIVIDUAL_EXCLUSIONS) {
            for (String code : keys) {
                sql.append(" AND instr(b.genre_keys, ?) = 0");
                args.add(":" + code + ":");
            }
        } else {
            // Keep the number of expressions and bind parameters bounded for large custom catalogues.
            sql.append(" AND NOT EXISTS (SELECT 1 FROM catalog_filter f WHERE f.kind = 'genre'")
                    .append(" AND instr(?, ':' || f.code || ':') > 0")
                    .append(" AND instr(b.genre_keys, ':' || f.code || ':') > 0)");
            args.add(":" + String.join(":", keys) + ":");
        }
    }

    public List<Inpx.Book> booksInSeries(String sourceKey, Inpx.Book anchor, int limit, int offset) {
        if (sourceKey == null || anchor == null || limit <= 0 || offset < 0) {
            return Collections.emptyList();
        }
        String seriesKey = normalize(orEmpty(anchor.series));
        if (seriesKey.isEmpty()) return Collections.emptyList();
        Set<String> authors = authorKeys(anchor.authors);
        List<String> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT ").append(BOOK_COLUMNS)
                .append(" FROM books b WHERE b.series_key = ? AND ").append(SOURCE_MATCH);
        args.add(seriesKey);
        args.add(sourceKey);
        if (authors.isEmpty()) {
            // An anonymous series label alone cannot identify a particular collection.
            sql.append(" AND b.archive = ? AND b.file_name = ?");
            args.add(anchor.archive);
            args.add(anchor.file);
        } else {
            sql.append(" AND EXISTS (SELECT 1 FROM book_author a WHERE a.book_id = b.id")
                    .append(" AND a.author_key IN (");
            int count = 0;
            for (String authorKey : authors) {
                if (count > 0) sql.append(", ");
                sql.append('?');
                args.add(authorKey);
                if (++count == 64) break;
            }
            sql.append("))");
        }
        sql.append(" ORDER BY ").append(SERIES_ORDER);
        return readBooks(sql, args, limit, offset);
    }

    private List<Inpx.Book> readBooks(StringBuilder sql, List<String> args, int limit, int offset) {
        int pageSize = appendPage(sql, args, limit, offset);
        List<Inpx.Book> result = new ArrayList<>(pageSize);
        try (Cursor cursor = getReadableDatabase().rawQuery(sql.toString(), args.toArray(new String[0]))) {
            while (cursor.moveToNext()) result.add(readBook(cursor));
        }
        return result;
    }

    private static int appendPage(StringBuilder sql, List<String> args, int limit, int offset) {
        int pageSize = Math.min(limit, MAX_PAGE_SIZE);
        sql.append(" LIMIT ? OFFSET ?");
        args.add(Integer.toString(pageSize));
        args.add(Integer.toString(offset));
        return pageSize;
    }

    private static Inpx.Book readBook(Cursor cursor) {
        String rawAuthors = cursor.getString(9);
        return new Inpx.Book(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getString(4), cursor.getString(5), cursor.getString(6), cursor.getLong(7),
                cursor.getString(8), rawAuthors == null || rawAuthors.isEmpty() ? null : rawAuthors);
    }

    static String normalizedQuery(String query) {
        String value = orEmpty(query);
        return normalize(value.length() > MAX_QUERY_LENGTH ? value.substring(0, MAX_QUERY_LENGTH) : value);
    }

    private static String prefixQuery(String normalized) {
        String[] tokens = normalized.split(" ", MAX_QUERY_TOKENS + 1);
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < Math.min(tokens.length, MAX_QUERY_TOKENS); index++) {
            if (index > 0) result.append(' ');
            result.append('"').append(tokens[index]).append("*\"");
        }
        return result.toString();
    }

    static String normalize(String value) {
        String lower = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder normalized = new StringBuilder(lower.length());
        boolean needsSpace = false;
        for (int index = 0; index < lower.length();) {
            int codePoint = lower.codePointAt(index);
            index += Character.charCount(codePoint);
            if (Character.isLetterOrDigit(codePoint)) {
                if (needsSpace) normalized.append(' ');
                normalized.appendCodePoint(codePoint == 'ё' ? 'е' : codePoint);
                needsSpace = false;
            } else {
                int category = Character.getType(codePoint);
                boolean combiningMark = category == Character.NON_SPACING_MARK
                        || category == Character.COMBINING_SPACING_MARK
                        || category == Character.ENCLOSING_MARK;
                if (!combiningMark && normalized.length() > 0) needsSpace = true;
            }
        }
        return normalized.toString();
    }
}
