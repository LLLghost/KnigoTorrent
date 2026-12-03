package ru.knigotor;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;
import ru.knigotor.core.TorrentRanges;

import java.io.IOException;
import java.util.Collections;

final class BookRatings {
    private BookRatings() {
    }

    static CatalogDb.Rating fetch(BookDetailsStore details, String sourceKey, Inpx.Book book,
                                  RatingsProvider.Connection opener) throws IOException {
        TorrentRanges.checkInterrupted();
        String isbn = details.isbn(sourceKey, book);
        String blocked = blockedReason(book, isbn);
        if (blocked != null) {
            return new CatalogDb.Rating(book.archive, book.file, null, 0, blocked, "", System.currentTimeMillis());
        }
        BookMetadataHints hints = BookMetadataHints.forBook(book, isbn);
        RatingsProvider.Result result = RatingsProvider.lookup(book.title, book.author, isbn,
                hints.titles, hints.authors, hints.fantlabUrl, opener);
        TorrentRanges.checkInterrupted();
        long foundAt = System.currentTimeMillis();
        if (result == null) {
            return new CatalogDb.Rating(book.archive, book.file, null, 0, CatalogDb.UNMATCHED_RATING, "", foundAt);
        }
        return new CatalogDb.Rating(book.archive, book.file, result.score, result.votes, result.provider, result.url, foundAt);
    }

    static String blockedReason(Inpx.Book book, String isbn) {
        if (!SeriesOrder.isKnownSeries(book)) return null;
        if (WorkIdentity.of("", book).collection) return "collection";
        SeriesOrder.Group work =
                SeriesOrder.arrange(book, Collections.singletonList(book), null, null, candidate -> isbn).current;
        if (work == null) return null;
        if (work.ambiguousEdition) return "edition";
        if (work.kind == SeriesOrder.Kind.COLLECTION) return "collection";
        return null;
    }
}
