package ru.knigotor;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

final class BrowseFiltersDialog {
    interface Apply {
        void filters(String language, String genre, Set<String> excludedGenres, int order);
    }

    private static final String[] SORT_LABELS = {"По умолчанию", "По названию", "По автору", "По оценке"};
    private static final int[] SORT_ORDERS = {
            CatalogDb.ORDER_DEFAULT, CatalogDb.ORDER_TITLE, CatalogDb.ORDER_AUTHOR, CatalogDb.ORDER_RATING
    };

    private final Activity activity;
    private final Appearance appearance;
    private final List<String> languages;
    private final List<String> genres;
    private final Apply apply;
    private String language;
    private String genre;
    private Set<String> excluded;
    private int order;

    BrowseFiltersDialog(Activity activity, Appearance appearance, List<String> languages, List<String> genres,
                        String language, String genre, Set<String> excluded, int order, Apply apply) {
        this.activity = activity;
        this.appearance = appearance;
        this.languages = languages;
        this.genres = genres;
        this.language = language;
        this.genre = genre;
        this.excluded = new LinkedHashSet<>(excluded);
        this.order = SORT_ORDERS[orderIndex(order)];
        this.apply = apply;
    }

    void show() {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(19), dp(7), dp(19), dp(8));
        Button languageRow = row(form);
        Button genreRow = row(form);
        Button excludeRow = row(form);
        Button orderRow = row(form);
        Runnable update = () -> {
            languageRow.setText("Язык · " + (language.isEmpty() ? "любой" : FilterLabels.language(language)));
            genreRow.setText("Жанр · " + (genre.isEmpty() ? "любой" : FilterLabels.genre(genre)));
            excludeRow.setText(excluded.isEmpty() ? "Чёрный список жанров"
                    : "Чёрный список жанров · " + excluded.size());
            orderRow.setText("Сортировка · " + SORT_LABELS[orderIndex(order)]);
        };
        update.run();
        languageRow.setOnClickListener(view -> choose("Язык", "Любой язык", languages, language,
                FilterLabels::language, choice -> { language = choice; update.run(); }));
        genreRow.setOnClickListener(view -> {
            ArrayList<String> includedGenres = new ArrayList<>(genres);
            includedGenres.removeAll(excluded);
            choose("Жанр", "Любой жанр", includedGenres, genre, FilterLabels::genre,
                    choice -> { genre = choice; update.run(); });
        });
        excludeRow.setOnClickListener(view -> chooseExcluded(update));
        orderRow.setOnClickListener(view -> new AlertDialog.Builder(activity).setTitle("Сортировка")
                .setSingleChoiceItems(SORT_LABELS, orderIndex(order), (dialog, which) -> {
                    order = SORT_ORDERS[which];
                    update.run();
                    dialog.dismiss();
                })
                .setNegativeButton("Отмена", null)
                .show());
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(form);
        new AlertDialog.Builder(activity).setTitle("Фильтры каталога").setView(scroll)
                .setNeutralButton("Сбросить", (dialog, which) ->
                        apply.filters("", "", Collections.emptySet(), CatalogDb.ORDER_DEFAULT))
                .setPositiveButton("Применить", (dialog, which) -> apply.filters(language, genre, excluded, order))
                .setNegativeButton("Отмена", null)
                .show();
    }

    static String summary(String language, String genre, Set<String> excluded, int order) {
        ArrayList<String> parts = new ArrayList<>(4);
        if (!language.isEmpty()) parts.add(FilterLabels.language(language));
        if (!genre.isEmpty()) parts.add(FilterLabels.genre(genre));
        if (!excluded.isEmpty()) parts.add("В чёрном списке: " + excluded.size());
        if (orderIndex(order) > 0) parts.add(SORT_LABELS[orderIndex(order)]);
        return String.join(" · ", parts);
    }

    private void chooseExcluded(Runnable onChanged) {
        Set<String> selected = new LinkedHashSet<>(excluded);
        List<String> codes = sorted(genres, FilterLabels::genre);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), dp(4), dp(12), dp(6));
        EditText search = new EditText(activity);
        search.setSingleLine(true);
        search.setTextSize(16);
        search.setHint("Найти жанр");
        body.addView(search, new LinearLayout.LayoutParams(-1, -2));
        ListView choices = new ListView(activity);
        choices.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        int available = activity.getResources().getConfiguration().screenHeightDp;
        body.addView(choices, new LinearLayout.LayoutParams(-1, dp(Math.max(100, Math.min(368, available / 2)))));
        ArrayList<String> visible = new ArrayList<>();
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_multiple_choice);
        choices.setAdapter(adapter);
        Runnable update = () -> {
            String q = search.getText().toString().trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
            visible.clear();
            ArrayList<String> labels = new ArrayList<>();
            for (String code : codes) {
                String label = FilterLabels.genre(code);
                if (q.isEmpty() || label.toLowerCase(Locale.ROOT).replace('ё', 'е').contains(q)
                        || code.toLowerCase(Locale.ROOT).contains(q)) {
                    visible.add(code);
                    labels.add(label);
                }
            }
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(labels);
            adapter.notifyDataSetChanged();
            choices.clearChoices();
            for (int position = 0; position < visible.size(); position++) {
                if (selected.contains(visible.get(position))) choices.setItemChecked(position, true);
            }
            choices.setSelection(0);
        };
        choices.setOnItemClickListener((parent, view, position, id) -> {
            String code = visible.get(position);
            if (choices.isItemChecked(position)) selected.add(code);
            else selected.remove(code);
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { update.run(); }
            @Override public void afterTextChanged(Editable text) {}
        });
        update.run();
        new AlertDialog.Builder(activity).setTitle("Чёрный список жанров").setView(body)
                .setNeutralButton("Очистить", (dialog, which) -> {
                    excluded.clear();
                    onChanged.run();
                })
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Готово", (dialog, which) -> {
                    excluded = selected;
                    if (excluded.contains(genre)) genre = "";
                    onChanged.run();
                }).show();
    }

    private void choose(String title, String any, List<String> options, String value, Function<String, String> name,
                        Consumer<String> onChoose) {
        List<String> codes = sorted(options, name);
        String[] names = new String[codes.size() + 1];
        names[0] = any;
        for (int i = 0; i < codes.size(); i++) {
            String label = name.apply(codes.get(i));
            String before = i > 0 ? name.apply(codes.get(i - 1)) : "";
            String after = i + 1 < codes.size() ? name.apply(codes.get(i + 1)) : "";
            names[i + 1] = label.equals(before) || label.equals(after)
                    ? label + " (" + codes.get(i) + ")" : label;
        }
        new AlertDialog.Builder(activity).setTitle(title)
                .setSingleChoiceItems(names, codes.indexOf(value) + 1, (dialog, which) -> {
                    onChoose.accept(which == 0 ? "" : codes.get(which - 1));
                    dialog.dismiss();
                })
                .setNegativeButton("Отмена", null).show();
    }

    private Button row(LinearLayout form) {
        Button view = new Button(activity);
        view.setTextColor(appearance.accent);
        view.setTextSize(15);
        view.setAllCaps(false);
        view.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        view.setMinHeight(dp(49));
        form.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private static List<String> sorted(List<String> options, Function<String, String> name) {
        ArrayList<String> codes = new ArrayList<>(options);
        codes.removeIf(String::isEmpty);
        Collator alphabet = Collator.getInstance(new Locale("ru"));
        codes.sort((left, right) -> {
            int cmp = alphabet.compare(name.apply(left), name.apply(right));
            return cmp != 0 ? cmp : left.compareTo(right);
        });
        return codes;
    }

    private static int orderIndex(int order) {
        for (int index = 0; index < SORT_ORDERS.length; index++) {
            if (SORT_ORDERS[index] == order) return index;
        }
        return 0;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
