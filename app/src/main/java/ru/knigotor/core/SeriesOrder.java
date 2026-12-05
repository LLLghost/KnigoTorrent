package ru.knigotor.core;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SeriesOrder {
    public enum Kind { BOOK, STORY, COLLECTION }

    @FunctionalInterface
    public interface PositionSource {
        BigDecimal position(Inpx.Book book);
    }

    @FunctionalInterface
    public interface EditionSource {
        String isbn(Inpx.Book book);
    }

    public static final class CollectionEdition {
        public final String key;
        public final String title;
        public final List<String> contents;
        public final int first;
        public final int last;

        private CollectionEdition(String key, String title, Work work, List<String> contents) {
            this.key = key;
            this.title = title;
            this.contents = Collections.unmodifiableList(contents);
            first = work.firstCovered.intValue();
            last = work.lastCovered.intValue();
        }

        public boolean contains(int position) {
            return position >= first && position <= last;
        }
    }

    public static final class Group {
        public final String title;
        public final Kind kind;
        public final BigDecimal position;
        public final BigDecimal firstCovered;
        public final BigDecimal lastCovered;
        public final boolean ambiguousEdition;
        public final Inpx.Book primary;
        public final List<Inpx.Book> editions;

        private Group(Work work, BigDecimal position, List<Inpx.Book> books, Inpx.Book anchor) {
            primary = pickEdition(books, anchor);
            title = work == null ? primary.title : work.title;
            kind = work == null ? Kind.BOOK : work.kind;
            this.position = position;
            firstCovered = work == null ? null : work.firstCovered;
            lastCovered = work == null ? null : work.lastCovered;
            ambiguousEdition = work != null && work.standalone != null;
            editions = Collections.unmodifiableList(new ArrayList<>(books));
        }

        public boolean contains(Inpx.Book book) {
            for (Inpx.Book edition : editions) {
                if (edition.sameBook(book)) return true;
            }
            return false;
        }
    }

    public static final class Result {
        public final boolean knownSeries;
        public final List<Group> numbered;
        public final List<Group> unnumbered;
        public final List<Group> extras;
        public final Group current;
        public final Group previous;
        public final Group next;

        private Result(boolean knownSeries, List<Group> groups, Inpx.Book anchor) {
            this.knownSeries = knownSeries;
            List<Group> ordered = new ArrayList<>();
            List<Group> unknown = new ArrayList<>();
            List<Group> additional = new ArrayList<>();
            Group selected = null;
            for (Group group : groups) {
                if (group.kind != Kind.BOOK) additional.add(group);
                else if (!group.ambiguousEdition) {
                    if (group.position != null) ordered.add(group);
                    else unknown.add(group);
                }
                if (group.contains(anchor)) selected = group;
            }
            Comparator<Group> byTitle = Comparator.comparing(group -> normalize(group.title));
            ordered.sort(Comparator.comparing((Group group) -> group.position).thenComparing(byTitle));
            unknown.sort(byTitle);
            additional.sort(Comparator
                    .comparing((Group group) -> group.firstCovered, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(byTitle));
            numbered = Collections.unmodifiableList(ordered);
            unnumbered = Collections.unmodifiableList(unknown);
            extras = Collections.unmodifiableList(additional);
            current = selected;
            Group before = null;
            Group after = null;
            if (selected != null) {
                BigDecimal first = selected.position == null ? selected.firstCovered : selected.position;
                BigDecimal last = selected.position == null ? selected.lastCovered : selected.position;
                if (first != null && last != null) {
                    for (Group group : ordered) {
                        if (group.position.compareTo(first) < 0
                                && (before == null || group.position.compareTo(before.position) > 0)) {
                            before = group;
                        }
                        if (group.position.compareTo(last) > 0) {
                            after = group;
                            break;
                        }
                    }
                }
            }
            previous = before;
            next = after;
        }
    }

    private static final Pattern EDITION_NOTE = Pattern.compile(
            "\\s*(?:\\[([^\\[\\]]+)\\]|\\(([^()]+)\\))\\s*$");
    private static final Pattern AUDIO_PREFIX = Pattern.compile(
            "(?iu)^(?:\\[(?:аудиокнига|аудио|audiobook|audio book)\\]"
                    + "|\\((?:аудиокнига|аудио|audiobook|audio book)\\)"
                    + "|(?:аудиокнига|аудио|audiobook|audio book)\\s*[:–—-])\\s*");
    private static final String MURDERBOT_SERIES_TITLE = "Дневники Киллербота";
    private static final List<String> MURDERBOT_AUTHORS = Collections.unmodifiableList(Arrays.asList(
            "Уэллс Марта", "Марта Уэллс", "Wells Martha", "Martha Wells"));
    private static final Set<String> MURDERBOT_AUTHOR_KEYS = new LinkedHashSet<>();
    private static final Map<Work, List<String>> WORK_TITLES = new HashMap<>();
    // FantLab bibliography of Martha Wells, in numbered-series order.
    private static final long[] FANTLAB_MAIN_WORKS = {
            912136L, 994841L, 994846L, 996149L, 1207601L, 1306288L, 1644083L, 2179735L
    };
    // ISBNs of standalone original-language editions listed by Tor/Macmillan.
    // These are cover sources, not evidence about the local download.
    private static final String[] ORIGINAL_COVER_ISBNS = {
            "9780765397522", "9781250186928", "9781250185433", "9781250185464",
            "9781250229847", "9781250765376", "9781250826985"
    };

    public static String standaloneCoverIsbn(Inpx.Book book, String isbn) {
        Work work = availabilityWork(book);
        if (work == null || work.kind != Kind.BOOK) return "";
        Work resolved = availabilityEdition(work, isbn);
        if (resolved == null || resolved.kind != Kind.BOOK) return "";
        BigDecimal number = resolved.standalone == null ? resolved.position : resolved.standalone.position;
        int index = number == null ? -1 : number.intValue() - 1;
        return index >= 0 && index < ORIGINAL_COVER_ISBNS.length ? ORIGINAL_COVER_ISBNS[index] : "";
    }

    private static final Map<String, Work> MURDERBOT_TITLES = new HashMap<>();
    private static final Map<Work, Map<String, Work>> KNOWN_EDITIONS = new HashMap<>();
    private static final Map<String, Work> ISBN_EDITIONS = new HashMap<>();
    private static final Map<Work, CollectionEdition> COLLECTION_EDITIONS = new LinkedHashMap<>();
    private static final Set<String> ENGLISH_WORK_TITLES = new LinkedHashSet<>();

    private static final Work FIRST;
    private static final Work FOURTH;
    private static final Work SEVENTH;
    private static final Work FIRST_OMNIBUS;
    private static final Work SECOND_OMNIBUS;
    private static final Work SEVENTH_COLLECTION;
    private static final Work WHOLE_COLLECTION;
    private static final Work WHOLE_COLLECTION_2023;

    static {
        for (String author : MURDERBOT_AUTHORS) MURDERBOT_AUTHOR_KEYS.add(normalize(author));

        // Tor/Macmillan's numbered series order, which differs from the story chronology.
        // https://us.macmillan.com/series/themurderbotdiaries
        // https://marthawells.com/murderbot.htm
        FIRST = register(book("Отказ всех систем", 1), "All Systems Red", "Все системы красные", "Полный отказ");
        register(book("Искусственное состояние", 2), "Artificial Condition", "Неестественная среда",
                "Дневники Бота-Убийцы. Неестественная среда");
        register(book("Нестандартный протокол", 3), "Rogue Protocol");
        FOURTH = register(book("Стратегия отхода", 4), "Exit Strategy");
        register(book("Сетевой эффект", 5), "Network Effect", "Сетевой эффект [книга 5. Сетевой эффект]");
        register(book("Телеметрия беглецов", 6), "Fugitive Telemetry", "Дневники Киллербота: Книга 6. Телеметрия беглецов");
        SEVENTH = register(book("Коллапс системы", 7), "System Collapse");
        register(book("Platform Decay", 8));

        // Alt titles: FantLab work912136, work1117395 and the catalog's translation titles.
        register(story("Импульсивное поведение"), "Compulsory", "The Future of Work: Compulsory",
                "Вынужденный", "Принуждённый");
        register(story("Дом: среда обитания, ареал, ниша, территория"), "Home: Habitat, Range, Niche, Territory");
        register(story("Чувства: засекречено"));
        register(story("Rapport: Friendship, Solidarity, Communion, Empathy"));

        // These Russian hardcover and ebook titles are also used for the standalone works.
        // https://fantlab.ru/edition253933
        // https://eksmo.ru/ebook/otkaz-vsekh-sistem-dnevniki-killerbota-1-2-ITD995124/
        // https://eksmo.ru/book/strategiya-otkhoda-ITD1107832/
        FIRST_OMNIBUS = register(collection("Отказ всех систем / Искусственное состояние", 1, 2),
                "Отказ всех систем (сборник)", "Отказ всех систем [сборник litres]",
                "Отказ всех систем [сборник литрес]", "Отказ всех систем [омнибус]",
                "Дневники Киллербота: Книга 1. Отказ всех систем. Книга 2. Искусственное состояние",
                "Отказ всех систем [книга 1. Отказ всех систем; книга 2. Искусственное состояние]",
                "Отказ всех систем [книга 1. Отказ всех систем; книга 2. Искусственное состояние] [сборник litres]");
        SECOND_OMNIBUS = register(collection("Нестандартный протокол / Стратегия отхода", 3, 4),
                "Стратегия отхода (сборник)", "Стратегия отхода [сборник litres]",
                "Стратегия отхода [сборник литрес]", "Стратегия отхода [омнибус]",
                "Дневники Киллербота: Книга 3. Нестандартный протокол. Книга 4. Стратегия отхода",
                "Стратегия отхода [книга 3. Нестандартный протокол; книга 4. Стратегия отхода]",
                "Стратегия отхода [книга 3. Нестандартный протокол; книга 4. Стратегия отхода] [сборник litres]");
        // https://fantlab.ru/edition414681
        SEVENTH_COLLECTION = register(collection("Коллапс системы [сборник]", 7, 7),
                "Коллапс системы [сборник litres]", "Коллапс системы [сборник литрес]");
        WHOLE_COLLECTION = register(collection(MURDERBOT_SERIES_TITLE, null, null),
                "Дневники Киллербота (сборник)", "The Murderbot Diaries", "Murderbot Diaries");
        // https://fantlab.ru/edition372253
        WHOLE_COLLECTION_2023 = register(collection("Дневники Киллербота [книги 1–6]", 1, 6),
                "Дневники Киллербота [книга 1–6]", "Дневники Киллербота [1–6]");
        // https://us.macmillan.com/books/9781250389824/themurderbotdiariesvol1/
        // https://us.macmillan.com/books/9781250389831/themurderbotdiariesvol2/
        // https://us.macmillan.com/books/9781250389848/themurderbotdiariesvol3/
        Work englishFirst = register(collection("The Murderbot Diaries Vol. 1", 1, 2),
                "The Murderbot Diaries Volume 1", "The Murderbot Diaries Vol. 1: All Systems Red, Artificial Condition");
        Work englishSecond = register(collection("The Murderbot Diaries Vol. 2", 3, 4),
                "The Murderbot Diaries Volume 2", "The Murderbot Diaries Vol. 2: Rogue Protocol, Exit Strategy");
        Work englishThird = register(collection("The Murderbot Diaries Vol. 3", 6, 7),
                "The Murderbot Diaries Volume 3", "The Murderbot Diaries Vol. 3: Fugitive Telemetry, System Collapse");
        registerEditions(FIRST, FIRST_OMNIBUS, "9785041052386", "9785041253066");
        registerEditions(FIRST, FIRST, "9780765397539", "9780765397522");
        registerEditions(FOURTH, SECOND_OMNIBUS, "9785041137878");
        registerEditions(FOURTH, FOURTH, "9781250191854", "9781250185464");
        registerEditions(SEVENTH, SEVENTH_COLLECTION, "9785042036224");
        registerEditions(WHOLE_COLLECTION, WHOLE_COLLECTION_2023, "9785041758325");
        registerEditions(englishFirst, englishFirst, "9781250389824");
        registerEditions(englishSecond, englishSecond, "9781250389831");
        registerEditions(englishThird, englishThird, "9781250389848");
        MURDERBOT_TITLES.put(normalize(FIRST.title), ambiguous(FIRST));
        MURDERBOT_TITLES.put(normalize(FOURTH.title), ambiguous(FOURTH));

        Collections.addAll(ENGLISH_WORK_TITLES, "all systems red", "artificial condition", "rogue protocol",
                "exit strategy", "network effect", "fugitive telemetry", "system collapse", "platform decay",
                "compulsory");

        registerCollection(FIRST_OMNIBUS, "murderbot-ru-1-2", "Отказ всех систем");
        registerCollection(SECOND_OMNIBUS, "murderbot-ru-3-4", "Стратегия отхода");
        registerCollection(WHOLE_COLLECTION_2023, "murderbot-ru-1-6", MURDERBOT_SERIES_TITLE);
        registerCollection(SEVENTH_COLLECTION, "murderbot-ru-7-stories", "Коллапс системы",
                "Импульсивное поведение", "Дом: среда обитания, ареал, ниша, территория", "Чувства: засекречено");
        registerCollection(englishFirst, "murderbot-en-1-2", englishFirst.title);
        registerCollection(englishSecond, "murderbot-en-3-4", englishSecond.title);
        registerCollection(englishThird, "murderbot-en-6-7", englishThird.title);
    }

    private SeriesOrder() {
    }

    private static final class Work {
        final String title;
        final Kind kind;
        final BigDecimal position;
        final BigDecimal firstCovered;
        final BigDecimal lastCovered;
        final Work standalone;

        Work(String title, Kind kind, BigDecimal position, BigDecimal firstCovered, BigDecimal lastCovered,
             Work standalone) {
            this.title = title;
            this.kind = kind;
            this.position = position;
            this.firstCovered = firstCovered;
            this.lastCovered = lastCovered;
            this.standalone = standalone;
        }
    }

    private static Work book(String title, int position) {
        return new Work(title, Kind.BOOK, BigDecimal.valueOf(position), null, null, null);
    }

    private static Work story(String title) {
        return new Work(title, Kind.STORY, null, null, null, null);
    }

    private static Work collection(String title, Integer start, Integer end) {
        return new Work(title, Kind.COLLECTION, null, start == null ? null : BigDecimal.valueOf(start),
                end == null ? null : BigDecimal.valueOf(end), null);
    }

    private static Work ambiguous(Work standalone) {
        return new Work(standalone.title, Kind.BOOK, null, null, null, standalone);
    }

    private static Work register(Work work, String... aliases) {
        MURDERBOT_TITLES.put(normalize(work.title), work);
        for (String alias : aliases) MURDERBOT_TITLES.put(normalize(alias), work);
        List<String> titles = new ArrayList<>();
        titles.add(work.title);
        Collections.addAll(titles, aliases);
        WORK_TITLES.put(work, Collections.unmodifiableList(titles));
        return work;
    }

    private static void registerEditions(Work work, Work edition, String... isbns) {
        Map<String, Work> entries = KNOWN_EDITIONS.computeIfAbsent(work, ignored -> new HashMap<>());
        for (String isbn : isbns) {
            entries.put(isbn, edition);
            ISBN_EDITIONS.put(isbn, edition);
        }
    }

    private static void registerCollection(Work work, String key, String title, String... stories) {
        boolean localized = containsCyrillic(title);
        Map<BigDecimal, String> parts = new TreeMap<>();
        for (Map.Entry<Work, List<String>> entry : WORK_TITLES.entrySet()) {
            BigDecimal position = entry.getKey().position;
            if (position == null || position.compareTo(work.firstCovered) < 0
                    || position.compareTo(work.lastCovered) > 0) continue;
            for (String name : entry.getValue()) {
                if (containsCyrillic(name) == localized) {
                    parts.put(position, name);
                    break;
                }
            }
        }
        List<String> contents = new ArrayList<>(parts.values());
        Collections.addAll(contents, stories);
        COLLECTION_EDITIONS.put(work, new CollectionEdition(key, title, work, contents));
    }

    /** An identified standalone part. Ambiguous index labels require matching ISBN evidence. */
    public static int knownBookNumber(Inpx.Book book, String isbn) {
        Work work = availabilityWork(book);
        if (work == null) return 0;
        Work edition = availabilityEdition(work, isbn);
        return edition == null || edition.position == null ? 0 : edition.position.intValue();
    }

    /** An exact search names a work, even if its label is also the title of a physical collection. */
    public static int knownBookNumber(String title, String author) {
        if (title == null || author != null && !author.trim().isEmpty()
                && !MURDERBOT_AUTHOR_KEYS.contains(normalize(author))) return 0;
        Work work = MURDERBOT_TITLES.get(normalize(title));
        if (work == null) return 0;
        Work standalone = work.standalone == null ? work : work.standalone;
        return standalone.position == null ? 0 : standalone.position.intValue();
    }

    /** Candidate names only. The indexed record still needs confirmation before being linked. */
    public static List<String> collectionTitleAliases(int position) {
        Set<String> names = new LinkedHashSet<>();
        for (Map.Entry<Work, CollectionEdition> entry : COLLECTION_EDITIONS.entrySet()) {
            CollectionEdition collection = entry.getValue();
            if (position != 0 && !collection.contains(position)) continue;
            names.add(collection.title);
            names.addAll(WORK_TITLES.getOrDefault(entry.getKey(), Collections.emptyList()));
        }
        if (names.isEmpty()) return Collections.emptyList();
        names.addAll(WORK_TITLES.get(WHOLE_COLLECTION));
        for (Map.Entry<Work, List<String>> entry : WORK_TITLES.entrySet()) {
            BigDecimal number = entry.getKey().position;
            if (number != null && (position == 0 || number.intValue() == position)) {
                names.addAll(entry.getValue());
            }
        }
        return new ArrayList<>(names);
    }

    /** Cheap title/author check before consulting the saved ISBN. */
    public static boolean mayBeCollection(Inpx.Book book) {
        Work work = availabilityWork(book);
        if (work == null) return false;
        if (work.kind == Kind.COLLECTION) return true;
        Work standalone = work.standalone == null ? work : work.standalone;
        if (standalone.position == null) return false;
        int number = standalone.position.intValue();
        for (CollectionEdition collection : COLLECTION_EDITIONS.values()) {
            if (collection.contains(number)) return true;
        }
        return false;
    }

    /** Recognizes only linked bibliographic records or a title corroborated by its known ISBN. */
    public static CollectionEdition confirmedCollection(Inpx.Book book, String isbn) {
        Work work = availabilityWork(book);
        if (work == null) return null;
        return COLLECTION_EDITIONS.get(availabilityEdition(work, isbn));
    }

    private static Work availabilityWork(Inpx.Book book) {
        if (book.authors.size() != 1 || !MURDERBOT_AUTHOR_KEYS.contains(normalize(book.authors.get(0)))) return null;
        String title = AUDIO_PREFIX.matcher(book.title).replaceFirst("");
        return knownWork(title, book.authors);
    }

    private static Work availabilityEdition(Work work, String isbn) {
        Work edition = classifyEdition(work, isbn, null);
        Work exact = ISBN_EDITIONS.get(canonicalIsbn(isbn));
        if (exact == null || exact == edition) return edition;
        CollectionEdition collection = COLLECTION_EDITIONS.get(exact);
        if (collection == null) return null;
        // Some index entries use only the first story's title or the generic series name.
        Work standalone = work.standalone == null ? work : work.standalone;
        return work == WHOLE_COLLECTION || standalone.position != null
                && collection.contains(standalone.position.intValue()) ? exact : null;
    }

    public static boolean isKnownSeries(Inpx.Book anchor) {
        return knownWork(anchor) != null;
    }

    /** Published Russian title for an identified book, or empty when no translation is known. */
    public static String localizedBookTitle(Inpx.Book book, String isbn) {
        Work work = onlineWork(book, isbn);
        return work != null && work.kind == Kind.BOOK && containsCyrillic(work.title) ? work.title : "";
    }

    public static String localizedSeriesTitle(Inpx.Book book) {
        return isKnownSeries(book) ? MURDERBOT_SERIES_TITLE : "";
    }

    public static List<String> authorAliases(Inpx.Book book) {
        return isKnownSeries(book) ? MURDERBOT_AUTHORS : Collections.emptyList();
    }

    /** Original and published alternate titles for an identified work, including other languages. */
    public static List<String> onlineTitleAliases(Inpx.Book book, String isbn) {
        Work work = onlineWork(book, isbn);
        return work == null ? Collections.emptyList() : WORK_TITLES.getOrDefault(work, Collections.emptyList());
    }

    public static String fantlabWorkUrl(Inpx.Book book, String isbn) {
        Work work = onlineWork(book, isbn);
        if (work == null || work.kind != Kind.BOOK || work.position == null) return "";
        int number = work.position.intValue();
        return number > 0 && number <= FANTLAB_MAIN_WORKS.length
                ? "https://fantlab.ru/work" + FANTLAB_MAIN_WORKS[number - 1] : "";
    }

    private static Work onlineWork(Inpx.Book book, String isbn) {
        for (String author : book.authors) {
            if (!MURDERBOT_AUTHOR_KEYS.contains(normalize(author))) return null;
        }
        Matcher qualifier = EDITION_NOTE.matcher(book.title);
        if (qualifier.find()) {
            String note = normalize(qualifier.group(1) == null ? qualifier.group(2) : qualifier.group(1));
            if (note.equals("сборник") || note.startsWith("сборник ")) return null;
        }
        Work work = knownWork(book);
        if (work == null || work.kind == Kind.COLLECTION) return null;
        Work identified = classifyEdition(work, book, null, candidate -> isbn);
        return identified.standalone == null && identified.kind != Kind.COLLECTION ? identified : null;
    }

    /** Bibliographic preview only; these aliases do not identify the selected file or edition. */
    public static List<String> previewTitleAliases(Inpx.Book book) {
        Work work = availabilityWork(book);
        return work == null || work.standalone == null ? Collections.emptyList()
                : WORK_TITLES.getOrDefault(work.standalone, Collections.emptyList());
    }

    public static String previewFantlabWorkUrl(Inpx.Book book) {
        Work work = availabilityWork(book);
        if (work == null || work.standalone == null) return "";
        int number = work.standalone.position.intValue();
        return number > 0 && number <= FANTLAB_MAIN_WORKS.length
                ? "https://fantlab.ru/work" + FANTLAB_MAIN_WORKS[number - 1] : "";
    }

    /** An index placeholder, not a known anthology or a named standalone novel. */
    public static boolean isSeriesPlaceholder(Inpx.Book book, String isbn) {
        Work work = availabilityWork(book);
        String title = normalize(book.title);
        if (work != null) {
            if (work != WHOLE_COLLECTION || confirmedCollection(book, isbn) != null) return false;
            return title.equals(normalize(MURDERBOT_SERIES_TITLE))
                    || title.equals("the murderbot diaries") || title.equals("murderbot diaries");
        }
        return book.seriesPosition == null && !book.authors.isEmpty()
                && !title.isEmpty() && title.equals(normalize(book.series));
    }

    public static List<String> firstBookTitles(Inpx.Book series) {
        return availabilityWork(series) == WHOLE_COLLECTION
                ? WORK_TITLES.getOrDefault(FIRST, Collections.emptyList()) : Collections.emptyList();
    }

    /** A bibliographic position without assuming anything about the contents of the indexed file. */
    public static int workPositionHint(Inpx.Book book) {
        Work work = availabilityWork(book);
        if (work == null || work.kind != Kind.BOOK) return 0;
        Work standalone = work.standalone == null ? work : work.standalone;
        return standalone.position == null ? 0 : standalone.position.intValue();
    }

    /** Bounded known series names, across languages and independent of local series tags. */
    public static List<String> numberedBookTitles(Inpx.Book series) {
        if (availabilityWork(series) != WHOLE_COLLECTION) return Collections.emptyList();
        Set<String> titles = new LinkedHashSet<>();
        for (Map.Entry<Work, List<String>> entry : WORK_TITLES.entrySet()) {
            if (entry.getKey().kind == Kind.BOOK && entry.getKey().position != null) {
                titles.addAll(entry.getValue());
            }
        }
        return new ArrayList<>(titles);
    }

    /** Positive cover number for a standalone candidate; never use the ordinal of a compilation. */
    public static BigDecimal seriesStartCandidate(Inpx.Book anchor, Inpx.Book book, String isbn) {
        if (isSeriesPlaceholder(book, isbn) || confirmedCollection(book, isbn) != null) return null;
        if (availabilityWork(anchor) == WHOLE_COLLECTION) {
            Work work = availabilityWork(book);
            if (work == null || work.kind != Kind.BOOK) return null;
            Work resolved = availabilityEdition(work, isbn);
            if (resolved == null || resolved.kind == Kind.COLLECTION) return null;
            // A label like “All Systems Red” is enough for navigation, not for identifying its file.
            return resolved.standalone == null ? resolved.position : resolved.standalone.position;
        }
        if (book.seriesPosition == null || book.seriesPosition.signum() <= 0
                || !normalize(book.series).equals(normalize(anchor.series))) return null;
        return book.seriesPosition;
    }

    /** Same-language aliases of an unambiguous main work, excluding same-title collections. */
    public static List<String> equivalentTitleKeys(String title, List<String> authors) {
        Work work = knownWork(title, authors);
        if (work == null || work.kind != Kind.BOOK || work.standalone != null) {
            return Collections.emptyList();
        }
        boolean cyrillic = containsCyrillic(title);
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Work> entry : MURDERBOT_TITLES.entrySet()) {
            if (entry.getValue() == work && containsCyrillic(entry.getKey()) == cyrillic) {
                result.add(entry.getKey());
            }
        }
        Collections.sort(result);
        return result;
    }

    public static boolean needsEditionEvidence(Inpx.Book book) {
        return needsEditionEvidence(knownWork(book));
    }

    public static boolean needsEditionEvidence(String title, List<String> authors) {
        return needsEditionEvidence(knownWork(title, authors));
    }

    /** Verified names of one standalone work, including its published translations. */
    public static List<String> downloadTitleAliases(String title, List<String> authors, String isbn) {
        if (authors.size() != 1 || !MURDERBOT_AUTHOR_KEYS.contains(normalize(authors.get(0)))) {
            return Collections.emptyList();
        }
        Work work = knownWork(title, authors);
        if (work == null || work.kind != Kind.BOOK) return Collections.emptyList();
        Work edition = classifyEdition(work, isbn, null);
        return edition.kind == Kind.BOOK && edition.standalone == null
                ? WORK_TITLES.getOrDefault(edition, Collections.emptyList()) : Collections.emptyList();
    }

    private static boolean needsEditionEvidence(Work work) {
        return work != null && (work.standalone != null || KNOWN_EDITIONS.containsKey(work));
    }

    /** Breaks title-based download grouping where the same name identifies multiple known editions. */
    public static boolean canShareDownloadVariants(Inpx.Book anchor, String anchorIsbn,
                                                    Inpx.Book candidate, String candidateIsbn) {
        Work anchorWork = knownWork(anchor);
        Work candidateWork = knownWork(candidate);
        if (!needsEditionEvidence(anchorWork) && !needsEditionEvidence(candidateWork)) return true;
        if (anchorWork == null || candidateWork == null) return false;
        Work anchorEdition = classifyEdition(anchorWork, anchor, null, book -> anchorIsbn);
        Work candidateEdition = classifyEdition(candidateWork, candidate, null, book -> candidateIsbn);
        return anchorEdition == candidateEdition && anchorEdition.standalone == null;
    }

    public static Result arrange(Inpx.Book anchor, List<Inpx.Book> candidates,
                                 PositionSource manual, PositionSource fb2) {
        return arrange(anchor, candidates, manual, fb2, null);
    }

    public static Result arrange(Inpx.Book anchor, List<Inpx.Book> candidates,
                                 PositionSource manual, PositionSource fb2, EditionSource editionSource) {
        return arrange(anchor, candidates, manual, fb2, editionSource, book -> false);
    }

    public static Result arrange(Inpx.Book anchor, List<Inpx.Book> candidates,
                                 PositionSource manual, PositionSource fb2, EditionSource editionSource,
                                 Predicate<Inpx.Book> collections) {
        boolean known = isKnownSeries(anchor);
        Map<String, Inpx.Book> source = new LinkedHashMap<>();
        for (Inpx.Book book : candidates) {
            source.putIfAbsent(locator(book), book);
        }
        source.putIfAbsent(locator(anchor), anchor);
        List<Group> groups = known
                ? knownGroups(source.values(), anchor, manual, editionSource, collections)
                : genericGroups(source.values(), anchor, manual, fb2, collections);
        return new Result(known, groups, anchor);
    }

    private static List<Group> knownGroups(Iterable<Inpx.Book> candidates, Inpx.Book anchor,
                                           PositionSource manual, EditionSource editionSource,
                                           Predicate<Inpx.Book> collections) {
        Map<Work, List<Inpx.Book>> works = new LinkedHashMap<>();
        Map<Inpx.Book, BigDecimal> overrides = new HashMap<>();
        for (Inpx.Book candidate : candidates) {
            Work work = knownWork(candidate);
            if (work == null) continue;
            BigDecimal override = position(manual, candidate);
            Work edition = classifyEdition(work, candidate, override, editionSource);
            if (edition.kind != Kind.COLLECTION && collections.test(candidate)) {
                edition = collection(candidate.title, null, null);
            }
            works.computeIfAbsent(edition, ignored -> new ArrayList<>()).add(candidate);
            if (override != null) overrides.put(candidate, override);
        }
        List<Group> groups = new ArrayList<>();
        for (Map.Entry<Work, List<Inpx.Book>> entry : works.entrySet()) {
            Work work = entry.getKey();
            List<Inpx.Book> books = entry.getValue();
            if (work.standalone != null || work == WHOLE_COLLECTION) {
                // Identical cover titles do not establish identical contents for these editions.
                for (Inpx.Book book : books) {
                    groups.add(new Group(work, null, Collections.singletonList(book), anchor));
                }
            } else {
                BigDecimal number = work.kind == Kind.BOOK ? groupOverride(work, books, overrides) : null;
                groups.add(new Group(work, number, books, anchor));
            }
        }
        return groups;
    }

    private static BigDecimal groupOverride(Work work, List<Inpx.Book> books,
                                            Map<Inpx.Book, BigDecimal> overrides) {
        BigDecimal selected = null;
        for (Inpx.Book book : books) {
            BigDecimal value = overrides.get(book);
            if (value == null) continue;
            if (selected != null && selected.compareTo(value) != 0) {
                return work.position;
            }
            selected = value;
        }
        return selected == null ? work.position : selected;
    }

    private static Work classifyEdition(Work work, Inpx.Book candidate, BigDecimal override,
                                         EditionSource source) {
        String isbn = source == null || !needsEditionEvidence(work) ? null : source.isbn(candidate);
        return classifyEdition(work, isbn, override);
    }

    private static Work classifyEdition(Work work, String isbn, BigDecimal override) {
        Work base = work.standalone == null ? work : work.standalone;
        Map<String, Work> editions = KNOWN_EDITIONS.get(base);
        if (editions != null) {
            Work edition = editions.get(canonicalIsbn(isbn));
            if (edition != null) return edition;
        }
        if (override != null && work.standalone != null
                && override.compareTo(work.standalone.position) == 0) return work.standalone;
        return work;
    }

    private static String canonicalIsbn(String value) {
        if (value == null) return "";
        String isbn = value.toUpperCase(Locale.ROOT).replaceAll("[^0-9X]", "");
        if (isbn.length() != 10 || !isbn.substring(0, 9).matches("[0-9]{9}")) return isbn;
        int isbn10Sum = 0;
        for (int index = 0; index < isbn.length(); index++) {
            char digit = isbn.charAt(index);
            isbn10Sum += (digit == 'X' ? 10 : digit - '0') * (10 - index);
        }
        if (isbn10Sum % 11 != 0) return "";
        String prefix = "978" + isbn.substring(0, 9);
        int sum = 0;
        for (int index = 0; index < prefix.length(); index++) {
            sum += (prefix.charAt(index) - '0') * (index % 2 == 0 ? 1 : 3);
        }
        return prefix + ((10 - sum % 10) % 10);
    }

    private static Work knownWork(Inpx.Book book) {
        return knownWork(book.title, book.authors);
    }

    private static Work knownWork(String title, List<String> authors) {
        for (String author : authors) {
            if (MURDERBOT_AUTHOR_KEYS.contains(normalize(author))) {
                Work exact = MURDERBOT_TITLES.get(normalize(title));
                if (exact != null) return exact;
                return MURDERBOT_TITLES.get(normalize(removeEditionNotes(title)));
            }
        }
        return null;
    }

    private static boolean containsCyrillic(String value) {
        for (int index = 0; index < value.length();) {
            int code = value.codePointAt(index);
            if (Character.UnicodeScript.of(code) == Character.UnicodeScript.CYRILLIC) return true;
            index += Character.charCount(code);
        }
        return false;
    }

    private static String removeEditionNotes(String title) {
        String result = title;
        for (Matcher trailing = EDITION_NOTE.matcher(result); trailing.find();
             trailing = EDITION_NOTE.matcher(result)) {
            String label = normalize(trailing.group(1) == null ? trailing.group(2) : trailing.group(1));
            String original = label.endsWith(" ru") ? label.substring(0, label.length() - 3) : label;
            if (!label.equals("лп") && !label.equals("litres") && !ENGLISH_WORK_TITLES.contains(original)) break;
            result = result.substring(0, trailing.start());
        }
        return result;
    }

    private static List<Group> genericGroups(Iterable<Inpx.Book> candidates, Inpx.Book anchor,
                                              PositionSource manual, PositionSource fb2,
                                              Predicate<Inpx.Book> collections) {
        Map<String, List<Inpx.Book>> titles = new LinkedHashMap<>();
        List<Group> groups = new ArrayList<>();
        String series = normalize(anchor.series);
        Set<String> anchorAuthors = authors(anchor);
        for (Inpx.Book candidate : candidates) {
            if (!candidate.sameBook(anchor) && (series.isEmpty() || !series.equals(normalize(candidate.series))
                    || Collections.disjoint(anchorAuthors, authors(candidate)))) continue;
            if (collections.test(candidate)) {
                Work collection = collection(candidate.title, null, null);
                groups.add(new Group(collection, null, Collections.singletonList(candidate), anchor));
                continue;
            }
            String title = normalize(candidate.title);
            String key = title.isEmpty() ? locator(candidate) : title;
            titles.computeIfAbsent(key, ignored -> new ArrayList<>()).add(candidate);
        }
        for (List<Inpx.Book> editions : titles.values()) {
            Map<BigDecimal, List<Inpx.Book>> byPosition = new TreeMap<>();
            List<Inpx.Book> unnumbered = new ArrayList<>();
            for (Inpx.Book edition : editions) {
                BigDecimal serial = position(manual, edition);
                if (serial == null) {
                    BigDecimal embedded = position(fb2, edition);
                    if (embedded != null && embedded.signum() != 0) serial = embedded;
                }
                if (serial == null) serial = edition.seriesPosition;
                if (serial == null) unnumbered.add(edition);
                else byPosition.computeIfAbsent(serial, ignored -> new ArrayList<>()).add(edition);
            }
            if (byPosition.size() == 1 && !unnumbered.isEmpty()) {
                byPosition.values().iterator().next().addAll(unnumbered);
                unnumbered.clear();
            }
            for (Map.Entry<BigDecimal, List<Inpx.Book>> positioned : byPosition.entrySet()) {
                groups.add(new Group(null, positioned.getKey(), positioned.getValue(), anchor));
            }
            if (!unnumbered.isEmpty()) groups.add(new Group(null, null, unnumbered, anchor));
        }
        return groups;
    }

    private static BigDecimal position(PositionSource source, Inpx.Book book) {
        return source == null ? null : source.position(book);
    }

    private static Set<String> authors(Inpx.Book book) {
        Set<String> names = new LinkedHashSet<>();
        for (String author : book.authors) {
            String name = normalize(author);
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }

    private static Inpx.Book pickEdition(List<Inpx.Book> books, Inpx.Book anchor) {
        for (Inpx.Book book : books) {
            if (book.sameBook(anchor)) return book;
        }
        for (Inpx.Book book : books) {
            if (!anchor.language.isEmpty() && anchor.language.equalsIgnoreCase(book.language)) return book;
        }
        return books.get(0);
    }

    private static String locator(Inpx.Book book) {
        return book.archive + '\0' + book.file;
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replace('ё', 'е')
                .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }
}
