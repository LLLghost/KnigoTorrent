package ru.knigotor;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class FilterLabels {
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru");
    private static final Map<String, String> GENRES = genreNames();

    private FilterLabels() {
    }

    public static String language(String code) {
        String raw = code == null ? "" : code.trim();
        String tag = raw.replace('_', '-');
        String key = tag.toLowerCase(Locale.ROOT);
        switch (key) {
            case "":
            case "und":
            case "unknown":
            case "n/a":
            case "0":
                return "Язык не указан";
            case "mul":
                return "Несколько языков";
            case "mis":
                return "Прочие языки";
            case "zxx":
                return "Без языкового содержания";
            default:
                break;
        }
        Locale locale = Locale.forLanguageTag(tag);
        String name = locale.getDisplayLanguage(RUSSIAN);
        if (name.isEmpty() || name.equalsIgnoreCase(locale.getLanguage())) {
            return raw;
        }
        String label = locale.getDisplayName(RUSSIAN);
        return label.substring(0, 1).toUpperCase(RUSSIAN) + label.substring(1);
    }

    public static String genre(String code) {
        String raw = code == null ? "" : code.trim();
        if (raw.isEmpty() || "unknown".equalsIgnoreCase(raw)) {
            return "Жанр не указан";
        }
        String label = GENRES.get(raw.toLowerCase(Locale.ROOT));
        return label == null ? raw : label;
    }

    // Codes from the FictionBook schema and extensions used in Flibusta catalogs.
    // https://github.com/gribuser/fb2/blob/master/FictionBookGenres.xsd
    private static Map<String, String> genreNames() {
        Map<String, String> names = new HashMap<>();
        label(names, "Фантастика", "sf_etc");
        label(names, "Научная фантастика", "sf", "sf_science_fiction");
        label(names, "Космическая фантастика", "sf_space");
        label(names, "Космоопера", "sf_space_opera");
        label(names, "Альтернативная история", "sf_history", "alternative_history");
        label(names, "Социальная фантастика", "sf_social");
        label(names, "Боевая фантастика", "sf_action");
        label(names, "Детективная фантастика", "sf_detective");
        label(names, "Эпическая фантастика", "sf_epic");
        label(names, "Героическая фантастика", "sf_heroic");
        label(names, "Юмористическая фантастика", "sf_humor");
        label(names, "Ироническая фантастика", "sf_irony");
        label(names, "Киберпанк", "sf_cyberpunk", "cyberpunk");
        label(names, "Стимпанк", "sf_stimpank", "sf_steampunk");
        label(names, "Постапокалипсис", "sf_postapocalyptic");
        label(names, "ЛитРПГ", "sf_litrpg", "litrpg");
        label(names, "Ужасы", "sf_horror");
        label(names, "Мистика", "sf_mystic");
        label(names, "Попаданцы", "popadancy", "popadanec", "sf_popadancy");
        label(names, "Хроноопера", "hronoopera");
        label(names, "Зарубежная фантастика", "foreign_sf");
        label(names, "Фэнтези", "sf_fantasy", "fantasy");
        label(names, "Городское фэнтези", "sf_fantasy_city", "city_fantasy");
        label(names, "Боевое фэнтези", "fantasy_fight");
        label(names, "Юмористическое фэнтези", "humor_fantasy");
        label(names, "Ироническое фэнтези", "sf_fantasy_irony");
        label(names, "Историческое фэнтези", "historical_fantasy");
        label(names, "Мифологическое фэнтези", "fairy_fantasy");
        label(names, "Русское фэнтези", "russian_fantasy");
        label(names, "Зарубежное фэнтези", "foreign_fantasy");
        label(names, "Технофэнтези", "sf_technofantasy");
        label(names, "Фэнтези о драконах", "dragon_fantasy");
        label(names, "Фэнтези о волшебниках", "magician_book");
        label(names, "Книги о вампирах", "vampire_book");
        label(names, "Современная сказка", "modern_tale");

        label(names, "Детективы", "detective");
        label(names, "Классические детективы", "det_classic");
        label(names, "Исторические детективы", "det_history");
        label(names, "Криминальные детективы", "det_crime");
        label(names, "Полицейские детективы", "det_police");
        label(names, "Иронические детективы", "det_irony");
        label(names, "Политические детективы", "det_political");
        label(names, "Шпионские детективы", "det_espionage");
        label(names, "Крутые детективы", "det_hard");
        label(names, "Уютные детективы", "det_cozy");
        label(names, "Зарубежные детективы", "foreign_detective");
        label(names, "Боевики", "det_action", "action");
        label(names, "Зарубежные боевики", "foreign_action");
        label(names, "Триллеры", "thriller");
        label(names, "Психологические триллеры", "thriller_psychological");
        label(names, "Приключения", "adventure", "adventures");
        label(names, "Прочие приключения", "adventur");
        label(names, "Исторические приключения", "adv_history");
        label(names, "Морские приключения", "adv_maritime");
        label(names, "Вестерны", "adv_western");
        label(names, "Книги о путешествиях", "adv_geo");
        label(names, "Природа и животные", "adv_animal");
        label(names, "Зарубежные приключения", "foreign_adventure");

        label(names, "Проза", "prose");
        label(names, "Современная проза", "prose_contemporary");
        label(names, "Классическая проза", "prose_classic");
        label(names, "Русская классика", "prose_rus_classic");
        label(names, "Советская классика", "prose_su_classics");
        label(names, "Историческая проза", "prose_history");
        label(names, "Военная проза", "prose_military");
        label(names, "Зарубежная проза", "foreign_prose");
        label(names, "Современная русская проза", "russian_contemporary");
        label(names, "Современная зарубежная проза", "foreign_contemporary",
                "foreign_contemporary_lit");
        label(names, "Магический реализм", "prose_magic");
        label(names, "Контркультура", "prose_counter");
        label(names, "Готические романы", "gothic_novel");
        label(names, "Романы", "roman", "novel");
        label(names, "Романы и повести", "great_story");
        label(names, "Зарубежные романы", "foreign_novel");
        label(names, "Повести", "narrative");
        label(names, "Рассказы", "short_story", "prose_short");
        label(names, "Рассказы и новеллы", "story");
        label(names, "Эссе", "essay", "essays");
        label(names, "Драма", "drama");
        label(names, "Драматургия", "dramaturgy");
        label(names, "Поэзия", "poetry");
        label(names, "Античная литература", "antique_ant");
        label(names, "Старинная литература", "antique");
        label(names, "Мифы и легенды", "antique_myths", "folklore");

        label(names, "Любовные романы", "love");
        label(names, "Современные любовные романы", "love_contemporary");
        label(names, "Исторические любовные романы", "love_history");
        label(names, "Короткие любовные романы", "love_short");
        label(names, "Остросюжетные любовные романы", "love_detective");
        label(names, "Любовная фантастика", "love_sf");
        label(names, "Любовное фэнтези", "love_fantasy");
        label(names, "Зарубежные любовные романы", "foreign_love");
        label(names, "Эротика", "love_erotica");
        label(names, "Детская литература", "children");
        label(names, "Детская проза", "child_prose");
        label(names, "Детская фантастика", "child_sf");
        label(names, "Детские детективы", "child_det");
        label(names, "Детские приключения", "child_adv");
        label(names, "Сказки", "child_tale");
        label(names, "Детские стихи", "child_verse");
        label(names, "Развивающие книги для детей", "child_education");
        label(names, "Юмор", "humor");
        label(names, "Юмористическая проза", "humor_prose");
        label(names, "Анекдоты", "humor_anecdote");
        label(names, "Юмористические стихи", "humor_verse");
        label(names, "Самиздат", "network_literature");
        label(names, "Фанфики", "fanfiction");
        label(names, "Комиксы", "comics");

        label(names, "Документальная литература", "nonfiction");
        label(names, "Зарубежная документальная литература", "foreign_desc");
        label(names, "Биографии и мемуары", "nonf_biography");
        label(names, "Публицистика", "nonf_publicism", "publicism");
        label(names, "Литературная критика", "nonf_criticism");
        label(names, "Наука и образование", "science", "sci_education");
        label(names, "Научно-популярная литература", "sci_popular");
        label(names, "История", "sci_history");
        label(names, "Философия", "sci_philosophy");
        label(names, "Психология", "psy_generic", "psychology");
        label(names, "Саморазвитие", "psy_personal");
        label(names, "Медицина", "sci_medicine");
        label(names, "Техническая литература", "sci_tech");
        label(names, "Компьютеры", "computers");
        label(names, "Программирование", "comp_programming");
        label(names, "Бизнес", "business", "popular_business");
        label(names, "Религия", "religion", "religiya", "relig");
        label(names, "Кулинария", "home_cooking");
        label(names, "Справочная литература", "reference");
        label(names, "Словари", "ref_dict");
        label(names, "Энциклопедии", "ref_encyc");
        label(names, "Периодика", "periodic", "newspapers");
        label(names, "Прочее", "other", "not_genred");
        return names;
    }

    private static void label(Map<String, String> names, String label, String... codes) {
        for (String code : codes) {
            names.put(code, label);
        }
    }
}
