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
        if ("collection".equals(blocked)) {
            CollectionMetadata metadata = CollectionMetadata.forEdition(SeriesOrder.confirmedCollection(book, isbn));
            IOException serviceError = null;
            long now = System.currentTimeMillis();
            if (metadata != null && metadata.hasRatingSource()) {
                try {
                    CollectionMetadata.Details found = metadata.lookup();
                    if (found != null && found.score != null) return collectionRating(book, metadata, found, now);
                } catch (IOException unavailable) {
                    TorrentRanges.checkInterrupted();
                    serviceError = unavailable;
                }
            }
            CatalogDb.Rating match = EditionMetadata.rating(book,
                    EditionMetadata.lookup(new EditionMetadata.Query(book, isbn)), now);
            if (match.score == null && serviceError != null) throw serviceError;
            return match;
        }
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

    static final String NO_COLLECTION_MATCH = "no-collection-match-v2";

    static boolean editionSpecific(CatalogDb.Rating rating) {
        return rating != null && (CollectionMetadata.LITRES.equals(rating.provider)
                || EditionMetadata.PROVIDER.equals(rating.provider));
    }

    static boolean mismatchedCollectionRating(Inpx.Book book, String isbn, CatalogDb.Rating rating) {
        return rating != null && rating.score != null && "collection".equals(blockedReason(book, isbn))
                && !editionSpecific(rating);
    }

    static String blockedReason(Inpx.Book book, String isbn) {
        if (WorkIdentity.of("", book).collection || SeriesOrder.confirmedCollection(book, isbn) != null) {
            return "collection";
        }
        if (!SeriesOrder.isKnownSeries(book)) return null;
        SeriesOrder.Group work =
                SeriesOrder.arrange(book, Collections.singletonList(book), null, null, candidate -> isbn).current;
        if (work == null) return null;
        if (work.ambiguousEdition) return "edition";
        if (work.kind == SeriesOrder.Kind.COLLECTION) return "collection";
        return null;
    }
}
