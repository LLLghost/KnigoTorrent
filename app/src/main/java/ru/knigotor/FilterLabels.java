package ru.knigotor;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class FilterLabels {
    private static final Map<String, Integer> GENRES = genreNames();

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
                return UiLanguage.text(R.string.filter_language_unspecified);
            case "mul":
                return UiLanguage.text(R.string.filter_language_multiple);
            case "mis":
                return UiLanguage.text(R.string.filter_language_other);
            case "zxx":
                return UiLanguage.text(R.string.filter_language_no_content);
            default:
                break;
        }
        Locale locale = Locale.forLanguageTag(tag);
        Locale displayLocale = UiLanguage.locale();
        String name = locale.getDisplayLanguage(displayLocale);
        if (name.isEmpty() || name.equalsIgnoreCase(locale.getLanguage())) {
            return raw;
        }
        String label = locale.getDisplayName(displayLocale);
        return label.substring(0, 1).toUpperCase(displayLocale) + label.substring(1);
    }

    public static String genre(String code) {
        String raw = code == null ? "" : code.trim();
        if (raw.isEmpty() || "unknown".equalsIgnoreCase(raw)) {
            return UiLanguage.text(R.string.filter_genre_unspecified);
        }
        Integer label = GENRES.get(raw.toLowerCase(Locale.ROOT));
        return label == null ? raw : UiLanguage.text(label);
    }

    // Codes from the FictionBook schema and extensions used in Flibusta catalogs.
    // https://github.com/gribuser/fb2/blob/master/FictionBookGenres.xsd
    private static Map<String, Integer> genreNames() {
        Map<String, Integer> names = new HashMap<>();
        label(names, R.string.filter_genre_sf_etc, "sf_etc");
        label(names, R.string.filter_genre_sf, "sf", "sf_science_fiction");
        label(names, R.string.filter_genre_sf_space, "sf_space");
        label(names, R.string.filter_genre_sf_space_opera, "sf_space_opera");
        label(names, R.string.filter_genre_sf_history, "sf_history", "alternative_history");
        label(names, R.string.filter_genre_sf_social, "sf_social");
        label(names, R.string.filter_genre_sf_action, "sf_action");
        label(names, R.string.filter_genre_sf_detective, "sf_detective");
        label(names, R.string.filter_genre_sf_epic, "sf_epic");
        label(names, R.string.filter_genre_sf_heroic, "sf_heroic");
        label(names, R.string.filter_genre_sf_humor, "sf_humor");
        label(names, R.string.filter_genre_sf_irony, "sf_irony");
        label(names, R.string.filter_genre_sf_cyberpunk, "sf_cyberpunk", "cyberpunk");
        label(names, R.string.filter_genre_sf_stimpank, "sf_stimpank", "sf_steampunk");
        label(names, R.string.filter_genre_sf_postapocalyptic, "sf_postapocalyptic");
        label(names, R.string.filter_genre_sf_litrpg, "sf_litrpg", "litrpg");
        label(names, R.string.filter_genre_sf_horror, "sf_horror");
        label(names, R.string.filter_genre_sf_mystic, "sf_mystic");
        label(names, R.string.filter_genre_popadancy, "popadancy", "popadanec", "sf_popadancy");
        label(names, R.string.filter_genre_hronoopera, "hronoopera");
        label(names, R.string.filter_genre_foreign_sf, "foreign_sf");
        label(names, R.string.filter_genre_sf_fantasy, "sf_fantasy", "fantasy");
        label(names, R.string.filter_genre_sf_fantasy_city, "sf_fantasy_city", "city_fantasy");
        label(names, R.string.filter_genre_fantasy_fight, "fantasy_fight");
        label(names, R.string.filter_genre_humor_fantasy, "humor_fantasy");
        label(names, R.string.filter_genre_sf_fantasy_irony, "sf_fantasy_irony");
        label(names, R.string.filter_genre_historical_fantasy, "historical_fantasy");
        label(names, R.string.filter_genre_fairy_fantasy, "fairy_fantasy");
        label(names, R.string.filter_genre_russian_fantasy, "russian_fantasy");
        label(names, R.string.filter_genre_foreign_fantasy, "foreign_fantasy");
        label(names, R.string.filter_genre_sf_technofantasy, "sf_technofantasy");
        label(names, R.string.filter_genre_dragon_fantasy, "dragon_fantasy");
        label(names, R.string.filter_genre_magician_book, "magician_book");
        label(names, R.string.filter_genre_vampire_book, "vampire_book");
        label(names, R.string.filter_genre_modern_tale, "modern_tale");

        label(names, R.string.filter_genre_detective, "detective");
        label(names, R.string.filter_genre_det_classic, "det_classic");
        label(names, R.string.filter_genre_det_history, "det_history");
        label(names, R.string.filter_genre_det_crime, "det_crime");
        label(names, R.string.filter_genre_det_police, "det_police");
        label(names, R.string.filter_genre_det_irony, "det_irony");
        label(names, R.string.filter_genre_det_political, "det_political");
        label(names, R.string.filter_genre_det_espionage, "det_espionage");
        label(names, R.string.filter_genre_det_hard, "det_hard");
        label(names, R.string.filter_genre_det_cozy, "det_cozy");
        label(names, R.string.filter_genre_foreign_detective, "foreign_detective");
        label(names, R.string.filter_genre_det_action, "det_action", "action");
        label(names, R.string.filter_genre_foreign_action, "foreign_action");
        label(names, R.string.filter_genre_thriller, "thriller");
        label(names, R.string.filter_genre_thriller_psychological, "thriller_psychological");
        label(names, R.string.filter_genre_adventure, "adventure", "adventures");
        label(names, R.string.filter_genre_adventur, "adventur");
        label(names, R.string.filter_genre_adv_history, "adv_history");
        label(names, R.string.filter_genre_adv_maritime, "adv_maritime");
        label(names, R.string.filter_genre_adv_western, "adv_western");
        label(names, R.string.filter_genre_adv_geo, "adv_geo");
        label(names, R.string.filter_genre_adv_animal, "adv_animal");
        label(names, R.string.filter_genre_foreign_adventure, "foreign_adventure");

        label(names, R.string.filter_genre_prose, "prose");
        label(names, R.string.filter_genre_prose_contemporary, "prose_contemporary");
        label(names, R.string.filter_genre_prose_classic, "prose_classic");
        label(names, R.string.filter_genre_prose_rus_classic, "prose_rus_classic");
        label(names, R.string.filter_genre_prose_su_classics, "prose_su_classics");
        label(names, R.string.filter_genre_prose_history, "prose_history");
        label(names, R.string.filter_genre_prose_military, "prose_military");
        label(names, R.string.filter_genre_foreign_prose, "foreign_prose");
        label(names, R.string.filter_genre_russian_contemporary, "russian_contemporary");
        label(names, R.string.filter_genre_foreign_contemporary, "foreign_contemporary",
                "foreign_contemporary_lit");
        label(names, R.string.filter_genre_prose_magic, "prose_magic");
        label(names, R.string.filter_genre_prose_counter, "prose_counter");
        label(names, R.string.filter_genre_gothic_novel, "gothic_novel");
        label(names, R.string.filter_genre_roman, "roman", "novel");
        label(names, R.string.filter_genre_great_story, "great_story");
        label(names, R.string.filter_genre_foreign_novel, "foreign_novel");
        label(names, R.string.filter_genre_narrative, "narrative");
        label(names, R.string.filter_genre_short_story, "short_story", "prose_short");
        label(names, R.string.filter_genre_story, "story");
        label(names, R.string.filter_genre_essay, "essay", "essays");
        label(names, R.string.filter_genre_drama, "drama");
        label(names, R.string.filter_genre_dramaturgy, "dramaturgy");
        label(names, R.string.filter_genre_poetry, "poetry");
        label(names, R.string.filter_genre_antique_ant, "antique_ant");
        label(names, R.string.filter_genre_antique, "antique");
        label(names, R.string.filter_genre_antique_myths, "antique_myths", "folklore");

        label(names, R.string.filter_genre_love, "love");
        label(names, R.string.filter_genre_love_contemporary, "love_contemporary");
        label(names, R.string.filter_genre_love_history, "love_history");
        label(names, R.string.filter_genre_love_short, "love_short");
        label(names, R.string.filter_genre_love_detective, "love_detective");
        label(names, R.string.filter_genre_love_sf, "love_sf");
        label(names, R.string.filter_genre_love_fantasy, "love_fantasy");
        label(names, R.string.filter_genre_foreign_love, "foreign_love");
        label(names, R.string.filter_genre_love_erotica, "love_erotica");
        label(names, R.string.filter_genre_children, "children");
        label(names, R.string.filter_genre_child_prose, "child_prose");
        label(names, R.string.filter_genre_child_sf, "child_sf");
        label(names, R.string.filter_genre_child_det, "child_det");
        label(names, R.string.filter_genre_child_adv, "child_adv");
        label(names, R.string.filter_genre_child_tale, "child_tale");
        label(names, R.string.filter_genre_child_verse, "child_verse");
        label(names, R.string.filter_genre_child_education, "child_education");
        label(names, R.string.filter_genre_humor, "humor");
        label(names, R.string.filter_genre_humor_prose, "humor_prose");
        label(names, R.string.filter_genre_humor_anecdote, "humor_anecdote");
        label(names, R.string.filter_genre_humor_verse, "humor_verse");
        label(names, R.string.filter_genre_network_literature, "network_literature");
        label(names, R.string.filter_genre_fanfiction, "fanfiction");
        label(names, R.string.filter_genre_comics, "comics");

        label(names, R.string.filter_genre_nonfiction, "nonfiction");
        label(names, R.string.filter_genre_foreign_desc, "foreign_desc");
        label(names, R.string.filter_genre_nonf_biography, "nonf_biography");
        label(names, R.string.filter_genre_nonf_publicism, "nonf_publicism", "publicism");
        label(names, R.string.filter_genre_nonf_criticism, "nonf_criticism");
        label(names, R.string.filter_genre_science, "science", "sci_education");
        label(names, R.string.filter_genre_sci_popular, "sci_popular");
        label(names, R.string.filter_genre_sci_history, "sci_history");
        label(names, R.string.filter_genre_sci_philosophy, "sci_philosophy");
        label(names, R.string.filter_genre_psy_generic, "psy_generic", "psychology");
        label(names, R.string.filter_genre_psy_personal, "psy_personal");
        label(names, R.string.filter_genre_sci_medicine, "sci_medicine");
        label(names, R.string.filter_genre_sci_tech, "sci_tech");
        label(names, R.string.filter_genre_computers, "computers");
        label(names, R.string.filter_genre_comp_programming, "comp_programming");
        label(names, R.string.filter_genre_business, "business", "popular_business");
        label(names, R.string.filter_genre_religion, "religion", "religiya", "relig");
        label(names, R.string.filter_genre_home_cooking, "home_cooking");
        label(names, R.string.filter_genre_reference, "reference");
        label(names, R.string.filter_genre_ref_dict, "ref_dict");
        label(names, R.string.filter_genre_ref_encyc, "ref_encyc");
        label(names, R.string.filter_genre_periodic, "periodic", "newspapers");
        label(names, R.string.filter_genre_other, "other", "not_genred");
        return names;
    }

    private static void label(Map<String, Integer> names, int label, String... codes) {
        for (String code : codes) {
            names.put(code, label);
        }
    }
}
