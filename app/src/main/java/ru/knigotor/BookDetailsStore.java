package ru.knigotor;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import ru.knigotor.core.Fb2Metadata;
import ru.knigotor.core.Inpx.Book;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class BookDetailsStore extends SQLiteOpenHelper {
    private static final Pattern NUMBER = Pattern.compile("(?:[0-9]{1,9}(?:[.,][0-9]{1,4})?|[.,][0-9]{1,4})");
    private static final Pattern PUNCTUATION = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final String LOCATOR = "source_key = ? AND archive = ? AND file_name = ?";
    private static final String INSERT_LOCATOR =
            "INSERT OR IGNORE INTO book_details(source_key, archive, file_name) VALUES (?, ?, ?)";
    private static final String CREATE_ANNOTATIONS = "CREATE TABLE online_annotation (source_key TEXT NOT NULL,"
            + " archive TEXT NOT NULL, file_name TEXT NOT NULL, text TEXT NOT NULL, provider TEXT NOT NULL,"
            + " PRIMARY KEY (source_key, archive, file_name)) WITHOUT ROWID";
    private static BookDetailsStore instance;

    static synchronized BookDetailsStore get(Context context) {
        if (instance == null) instance = new BookDetailsStore(context);
        return instance;
    }

    BookDetailsStore(Context context) {
        super(context.getApplicationContext(), "book-details.db", null, 2);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE book_details (source_key TEXT NOT NULL, archive TEXT NOT NULL,"
                + " file_name TEXT NOT NULL, annotation TEXT, embedded_number TEXT, isbn TEXT,"
                + " manual_number TEXT, PRIMARY KEY (source_key, archive, file_name)) WITHOUT ROWID");
        db.execSQL(CREATE_ANNOTATIONS);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int from, int to) {
        if (from == 1 && to == 2) db.execSQL(CREATE_ANNOTATIONS);
        else throw new IllegalStateException("Неизвестная версия метаданных книг.");
    }

    String annotation(String sourceKey, Book book) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT annotation FROM book_details WHERE " + LOCATOR, locator(sourceKey, book))) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    String isbn(String sourceKey, Book book) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT isbn FROM book_details WHERE " + LOCATOR, locator(sourceKey, book))) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    OnlineAnnotation onlineAnnotation(String sourceKey, Book book) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT text, provider FROM online_annotation WHERE " + LOCATOR, locator(sourceKey, book))) {
            return cursor.moveToFirst() ? new OnlineAnnotation(cursor.getString(0), cursor.getString(1)) : null;
        }
    }

    void saveOnlineAnnotation(String sourceKey, Book book, String text, String provider) {
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO online_annotation"
                + " (source_key, archive, file_name, text, provider) VALUES (?, ?, ?, ?, ?)",
                new Object[]{sourceKey, book.archive, book.file, text, provider});
    }

    static final class OnlineAnnotation {
        final String text;
        final String provider;

        OnlineAnnotation(String text, String provider) {
            this.text = text;
            this.provider = provider;
        }
    }

    void saveMetadata(String sourceKey, Book book, Fb2Metadata metadata) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            db.execSQL(INSERT_LOCATOR, locator(sourceKey, book));
            db.execSQL("UPDATE book_details SET annotation = ?, embedded_number = ?, isbn = ? WHERE " + LOCATOR,
                    new Object[]{metadata.annotation, matchingNumber(book, metadata), metadata.isbn,
                            sourceKey, book.archive, book.file});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void setManualNumber(String sourceKey, Book book, BigDecimal number) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            if (number != null) db.execSQL(INSERT_LOCATOR, locator(sourceKey, book));
            db.execSQL("UPDATE book_details SET manual_number = ? WHERE " + LOCATOR,
                    new Object[]{number == null ? null : number.toPlainString(), sourceKey, book.archive, book.file});
            db.execSQL("DELETE FROM book_details WHERE annotation IS NULL AND manual_number IS NULL AND " + LOCATOR,
                    locator(sourceKey, book));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    Map<String, OrderInfo> orderedMetadata(String sourceKey) {
        Map<String, OrderInfo> result = new HashMap<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT archive, file_name, embedded_number, isbn, manual_number FROM book_details"
                        + " WHERE source_key = ?", new String[]{sourceKey})) {
            while (cursor.moveToNext()) {
                result.put(key(cursor.getString(0), cursor.getString(1)), new OrderInfo(
                        parseNumber(cursor.getString(2)), cursor.getString(3), parseNumber(cursor.getString(4))));
            }
        }
        return result;
    }

    static String key(Book book) {
        return key(book.archive, book.file);
    }

    private static String key(String archive, String file) {
        return archive.length() + ":" + archive + file;
    }

    private static String[] locator(String sourceKey, Book book) {
        return new String[]{sourceKey, book.archive, book.file};
    }

    private static String matchingNumber(Book book, Fb2Metadata metadata) {
        String series = normalize(book.series);
        if (series.isEmpty()) return null;
        BigDecimal found = null;
        for (Fb2Metadata.Sequence sequence : metadata.sequences) {
            if (!series.equals(normalize(sequence.title))) continue;
            BigDecimal number = parseNumber(sequence.number);
            if (number == null) continue;
            if (found != null && found.compareTo(number) != 0) return null;
            found = number;
        }
        return found != null ? found.toPlainString() : null;
    }

    static BigDecimal parseNumber(String value) {
        if (value == null) return null;
        value = value.trim();
        if (!NUMBER.matcher(value).matches()) return null;
        BigDecimal parsed = new BigDecimal(value.replace(',', '.'));
        return parsed.signum() > 0 ? parsed.stripTrailingZeros() : null;
    }

    private static String normalize(String text) {
        String value = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('ё', 'е');
        return PUNCTUATION.matcher(value).replaceAll(" ").trim();
    }

    static final class OrderInfo {
        final BigDecimal embedded;
        final String isbn;
        final BigDecimal manual;

        OrderInfo(BigDecimal embedded, String isbn, BigDecimal manual) {
            this.embedded = embedded;
            this.isbn = isbn;
            this.manual = manual;
        }
    }
}
