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
        SeriesOrder.CollectionEdition edition = SeriesOrder.confirmedCollection(book, isbn);
        if (edition != null) {
            CollectionMetadata metadata = CollectionMetadata.forEdition(edition);
            CollectionMetadata.Details found = metadata == null ? null : metadata.lookup();
            return collectionRating(book, metadata, found, System.currentTimeMillis());
        }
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

    static CatalogDb.Rating collectionRating(Inpx.Book book, CollectionMetadata metadata,
                                             CollectionMetadata.Details found, long now) {
        if (metadata != null && found != null && found.score != null) {
            return new CatalogDb.Rating(book.archive, book.file, found.score, found.votes,
                    CollectionMetadata.LITRES, metadata.url, now);
        }
        return new CatalogDb.Rating(book.archive, book.file, null, 0,
                metadata != null && metadata.hasRatingSource() ? NO_COLLECTION_MATCH : "collection", "", now);
    }

    static final String NO_COLLECTION_MATCH = "no-collection-match-v1";

    static boolean hasCollectionRatingSource(Inpx.Book book, String isbn) {
        CollectionMetadata metadata = CollectionMetadata.forEdition(SeriesOrder.confirmedCollection(book, isbn));
        return metadata != null && metadata.hasRatingSource();
    }

    static String blockedReason(Inpx.Book book, String isbn) {
        if (!SeriesOrder.isKnownSeries(book)) return null;
        if (WorkIdentity.of("", book).collection || SeriesOrder.confirmedCollection(book, isbn) != null) {
            return "collection";
        }
        SeriesOrder.Group work =
                SeriesOrder.arrange(book, Collections.singletonList(book), null, null, candidate -> isbn).current;
        if (work == null) return null;
        if (work.ambiguousEdition) return "edition";
        if (work.kind == SeriesOrder.Kind.COLLECTION) return "collection";
        return null;
    }
}
