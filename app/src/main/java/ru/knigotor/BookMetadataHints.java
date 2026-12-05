package ru.knigotor;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class BookMetadataHints {
    private static final String FANTLAB = "https://fantlab.ru/work";
    private static final List<String> TOLKIEN = Arrays.asList(
            "Дж. Р. Р. Толкин", "Джон Рональд Руэл Толкин", "Джон Рональд Руэль Толкин",
            "Джон Рональд Руэл Толкиен", "J. R. R. Tolkien", "John Ronald Reuel Tolkien");
    // Individual works listed under the FantLab entry for The Lord of the Rings (work1693).
    private static final List<BookMetadataHints> TOLKIEN_VOLUMES = Arrays.asList(
            tolkien(1667, "Братство Кольца", "The Fellowship of the Ring", "Хранители", "Хранители Кольца",
                    "Дружество кольца", "Содружество кольца", "Товарищество кольца"),
            tolkien(1668, "Две твердыни", "The Two Towers", "Две башни", "Две крепости"),
            tolkien(1669, "Возвращение Короля", "The Return of the King", "Возвращение Государя"));
    private static final BookMetadataHints NONE =
            new BookMetadataHints(Collections.emptyList(), Collections.emptyList(), "");

    final List<String> titles;
    final List<String> authors;
    final String fantlabUrl;

    private BookMetadataHints(List<String> titles, List<String> authors, String fantlabUrl) {
        this.titles = titles;
        this.authors = authors;
        this.fantlabUrl = fantlabUrl;
    }

    static BookMetadataHints noHints() {
        return NONE;
    }

    static BookMetadataHints forBook(Inpx.Book book, String isbn) {
        List<String> titles = SeriesOrder.onlineTitleAliases(book, isbn);
        if (!titles.isEmpty()) {
            return new BookMetadataHints(titles, SeriesOrder.authorAliases(book), SeriesOrder.fantlabWorkUrl(book, isbn));
        }
        WorkIdentity identity = WorkIdentity.of("", book);
        if (identity.collection) return NONE;
        if (book.authors.size() == 1) {
            for (BookMetadataHints volume : TOLKIEN_VOLUMES) {
                if (volume.titles.stream().noneMatch(alias -> identity.titleKey.equals(CatalogDb.normalize(alias)))) {
                    continue;
                }
                for (String author : volume.authors) {
                    if (MetadataNames.sameAuthors(book.authors, Collections.singletonList(author))) return volume;
                }
            }
        }
        return identity.title.equals(book.title) ? NONE
                : new BookMetadataHints(Collections.singletonList(identity.title), Collections.emptyList(), "");
    }

    static BookMetadataHints forSeriesGroup(SeriesOrder.Group group, String isbn) {
        Inpx.Book book = group.primary;
        BookMetadataHints hints = forBook(book, isbn);
        if (!hints.fantlabUrl.isEmpty() || group.kind != SeriesOrder.Kind.BOOK || group.ambiguousEdition) return hints;

        // The series resolver can confirm a standalone work from another local edition or
        // a saved book number even when the visible row does not carry its ISBN.
        String work = SeriesOrder.previewFantlabWorkUrl(book);
        return work.isEmpty() ? hints : new BookMetadataHints(SeriesOrder.previewTitleAliases(book),
                SeriesOrder.authorAliases(book), work);
    }

    static final class CoverIdentity {
        final String key;
        final String publisherIsbn;
        final int fantlabEdition;
        final boolean collection;
        final EditionMetadata.Query editionQuery;

        CoverIdentity(String key, String publisherIsbn, int fantlabEdition, boolean collection) {
            this(key, publisherIsbn, fantlabEdition, collection, null);
        }

        CoverIdentity(String key, String publisherIsbn, int fantlabEdition, boolean collection,
                      EditionMetadata.Query editionQuery) {
            this.key = key;
            this.publisherIsbn = publisherIsbn;
            this.fantlabEdition = fantlabEdition;
            this.collection = collection;
            this.editionQuery = editionQuery;
        }

        boolean known() {
            return fantlabEdition > 0 || !publisherIsbn.isEmpty();
        }
    }

    static CoverIdentity cover(Inpx.Book book, String isbn, SeriesOrder.CollectionEdition knownCollection) {
        SeriesOrder.CollectionEdition collection = knownCollection != null ? knownCollection
                : SeriesOrder.confirmedCollection(book, isbn);
        if (collection != null) {
            CollectionMetadata metadata = CollectionMetadata.forEdition(collection);
            return new CoverIdentity("collection:" + collection.key, "", metadata == null ? 0 : metadata.fantlabId,
                    true, new EditionMetadata.Query(book, isbn));
        }
        if (WorkIdentity.of("", book).collection) {
            EditionMetadata.Query query = new EditionMetadata.Query(book, isbn);
            return new CoverIdentity("generic-collection:" + query.coverKey(), "", 0, true, query);
        }
        String original = SeriesOrder.standaloneCoverIsbn(book, isbn);
        return new CoverIdentity(original.isEmpty() ? "" : "standalone:" + original, original, 0, false);
    }

    private static BookMetadataHints tolkien(int id, String... titles) {
        return new BookMetadataHints(Arrays.asList(titles), TOLKIEN, FANTLAB + id);
    }
}
