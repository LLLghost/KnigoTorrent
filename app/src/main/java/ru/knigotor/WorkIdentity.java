package ru.knigotor;

import ru.knigotor.core.Inpx;
import ru.knigotor.core.SeriesOrder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Identifies matching catalog records using bibliographic labels available without a download. */
final class WorkIdentity {
    private static final Pattern TRAILING_NOTE =
            Pattern.compile("(?:\\[([^\\[\\]]+)\\]|\\(([^()]+)\\))\\s*$");
    private static final String[] AUDIO_PREFIXES = {"аудиокнига", "аудио", "audiobook", "audio book"};
    private static final Pattern AUDIO_PREFIX = Pattern.compile(
            "(?iu)^(?:\\[(?:аудиокнига|аудио|audiobook|audio book)\\]"
                    + "|\\((?:аудиокнига|аудио|audiobook|audio book)\\)"
                    + "|(?:аудиокнига|аудио|audiobook|audio book)\\s*[:–—-])\\s*");
    private static final Pattern NUMBERED_BOOK = Pattern.compile("(?:^| )(?:книга|том|book|volume) [0-9]+(?: |$)");
    private static final Set<String> COLLECTION_WORDS = set(
            "сборник", "антология", "омнибус", "collection", "anthology", "omnibus");
    private static final Set<String> EDITION_NOTES = set(
            "litres", "литрес", "лп", "си", "любительский перевод", "фанатский перевод",
            "официальный перевод", "аудиокнига", "аудио", "audiobook", "audio book",
            "fb2", "epub", "pdf", "mobi", "rtf", "txt", "mp3", "m4a", "m4b", "flac", "ogg");

    final String key;
    final String title;
    final String titleKey;
    final boolean collection;
    private final boolean identified;
    private final List<String> aliases;

    private WorkIdentity(String key, String title, String titleKey, boolean collection, boolean identified,
                         List<String> aliases) {
        this.key = key;
        this.title = title;
        this.titleKey = titleKey;
        this.collection = collection;
        this.identified = identified;
        this.aliases = aliases;
    }

    static WorkIdentity of(String sourceKey, Inpx.Book book) {
        String title = book.title.trim();
        if (BookMedia.audio(book)) title = AUDIO_PREFIX.matcher(title).replaceFirst("");
        boolean collection = false;
        for (Matcher trailing = TRAILING_NOTE.matcher(title); trailing.find();
             trailing = TRAILING_NOTE.matcher(title)) {
            String note = CatalogDb.normalize(trailing.group(1) == null ? trailing.group(2) : trailing.group(1));
            int space = note.indexOf(' ');
            String first = space == -1 ? note : note.substring(0, space);
            if (COLLECTION_WORDS.contains(first)) {
                collection = true;
                // A named anthology or a list of included works can be a genuinely different work.
                if (space != -1 && !EDITION_NOTES.contains(note.substring(space + 1))) break;
            } else if (!EDITION_NOTES.contains(note)
                    && !(BookMedia.audio(book) && (note.startsWith("читает ") || note.startsWith("озвучивает ")))) {
                break;
            }
            title = title.substring(0, trailing.start()).trim();
        }
        if (title.isEmpty()) title = book.title;
        String titleKey = CatalogDb.normalize(title);
        if (!collection) collection = hasMultipleVolumes(titleKey) || hasCollectionPrefix(title);
        List<String> names = book.authors.isEmpty() ? Inpx.authorsFromLabel(book.author) : book.authors;
        String authors = canonicalAuthors(names);
        boolean identified = !titleKey.isEmpty() && !authors.isEmpty();
        List<String> aliases = identified && !collection ? SeriesOrder.equivalentTitleKeys(title, names)
                : Collections.emptyList();
        String workTitle = aliases.isEmpty() ? titleKey : CatalogDb.normalize(aliases.get(0));
        String key = identified ? (collection ? "collection" : "book") + '\0' + workTitle + '\0' + authors
                : "file" + '\0' + sourceKey + '\0' + CatalogDb.ratingKey(book);
        return new WorkIdentity(key, title, titleKey, collection, identified, aliases);
    }

    List<String> titlePrefixes(List<String> downloadAliases) {
        if (!identified) return Collections.emptyList();
        Set<String> titles = new LinkedHashSet<>();
        titles.add(titleKey);
        for (String alias : aliases) titles.add(CatalogDb.normalize(alias));
        for (String alias : downloadAliases) titles.add(CatalogDb.normalize(alias));
        List<String> prefixes = new ArrayList<>(titles.size() * (1 + AUDIO_PREFIXES.length));
        for (String title : titles) addTitlePrefixes(prefixes, title);
        return prefixes;
    }

    static void addTitlePrefixes(Collection<String> prefixes, String title) {
        prefixes.add(title);
        for (String prefix : AUDIO_PREFIXES) prefixes.add(prefix + " " + title);
    }

    private static String canonicalAuthors(List<String> authors) {
        Set<String> identities = new TreeSet<>();
        for (String author : authors) {
            String normalized = CatalogDb.normalize(author);
            if (normalized.isEmpty()) continue;
            String[] names = normalized.split(" ");
            Arrays.sort(names);
            identities.add(String.join(" ", names));
        }
        return String.join("\u0001", identities);
    }

    private static boolean hasMultipleVolumes(String title) {
        Matcher match = NUMBERED_BOOK.matcher(title);
        if (!match.find()) return false;
        return match.find(match.end() - 1);
    }

    private static boolean hasCollectionPrefix(String title) {
        int colon = title.indexOf(':');
        return colon > 0 && COLLECTION_WORDS.contains(CatalogDb.normalize(title.substring(0, colon)));
    }

    private static Set<String> set(String... values) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
    }
}
