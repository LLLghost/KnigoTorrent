package ru.knigotor;

import static ru.knigotor.UiLanguage.text;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import ru.knigotor.core.Inpx.Book;
import ru.knigotor.core.SeriesOrder;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class BookCardDialog {
    private static final Pattern COLLECTION_NOTE = Pattern.compile(
            "(?iu)\\s*(?:\\[сборник(?:\\s[^\\]]*)?\\]|\\(сборник(?:\\s[^)]*)?\\))\\s*$");
    private static final Pattern SERIES_NOTE = Pattern.compile("(?iu)\\s*\\[[a-zа-яё]\\]\\s*$");

    interface SeriesLookup {
        void load(Book book, Consumer<SeriesOrder.Result> onResult);
    }

    interface AnnotationLookup {
        Runnable load(Book book, Consumer<String> progress, BiConsumer<String, String> onResult);
    }

    interface EditionLookup {
        Runnable load(Book book, BiConsumer<Boolean, String> callback);
    }

    interface RatingLookup {
        Runnable load(Book book, boolean fetch, BiConsumer<CatalogDb.Rating, String> onResult);
    }

    interface NumberEditor {
        void save(Book book, BigDecimal number, Consumer<Boolean> onResult);
    }

    static final class DownloadChoice {
        final String label;
        final String extension;
        final long bytes;
        final Runnable action;

        DownloadChoice(String label, Runnable action) {
            this(label, formatName(label), 0, action);
        }

        DownloadChoice(String label, String extension, long bytes, Runnable action) {
            this.label = label;
            this.extension = extension == null ? "" : extension;
            this.bytes = bytes;
            this.action = action;
        }

        String displayFormat() {
            return extension.matches("[a-zA-Z0-9]{2,8}")
                    ? extension.toUpperCase(Locale.ROOT) : formatName(label);
        }
    }

    interface SeriesChoices {
        void load(Book book, Consumer<WorkChoices> complete);
    }

    static final class LanguageChoice {
        final String language;
        final List<DownloadChoice> text;
        final DownloadChoice audio;
        final Runnable openSaved;

        LanguageChoice(String language, List<DownloadChoice> text, DownloadChoice audio, Runnable openSaved) {
            this.language = language == null ? "" : language;
            this.text = Collections.unmodifiableList(new ArrayList<>(text));
            this.audio = audio;
            this.openSaved = openSaved;
        }

        boolean downloadable() {
            return !text.isEmpty() || audio != null;
        }

        boolean actionable() {
            return downloadable() || openSaved != null;
        }

        String name() {
            return FilterLabels.language(language);
        }
    }

    static final class WorkChoices {
        final String displayTitle;
        final List<LanguageChoice> languages;
        final String isbn;
        final List<CollectionChoice> collections;
        final String collectionContents;
        final boolean unverifiedEdition;

        WorkChoices(String displayTitle, List<LanguageChoice> languages, String isbn) {
            this(displayTitle, languages, isbn, Collections.emptyList(), "");
        }

        WorkChoices(String displayTitle, List<LanguageChoice> languages, String isbn,
                    List<CollectionChoice> collections, String collectionContents) {
            this(displayTitle, languages, isbn, collections, collectionContents, false);
        }

        WorkChoices(String displayTitle, List<LanguageChoice> languages, String isbn,
                    List<CollectionChoice> collections, String collectionContents, boolean unverifiedEdition) {
            this.displayTitle = displayTitle;
            List<LanguageChoice> available = new ArrayList<>();
            for (LanguageChoice language : languages) if (language.actionable()) available.add(language);
            this.languages = Collections.unmodifiableList(available);
            this.isbn = isbn;
            List<CollectionChoice> bundles = new ArrayList<>();
            for (CollectionChoice collection : collections) if (collection.choice.actionable()) bundles.add(collection);
            this.collections = Collections.unmodifiableList(bundles);
            this.collectionContents = collectionContents == null ? "" : collectionContents;
            this.unverifiedEdition = unverifiedEdition;
        }
    }

    static final class CollectionChoice {
        final String title;
        final String contents;
        final LanguageChoice choice;

        CollectionChoice(String title, String contents, LanguageChoice choice) {
            this.title = title;
            this.contents = contents == null ? "" : contents;
            this.choice = choice;
        }

        String label() {
            return text(R.string.book_collection_label, choice.name(), title);
        }
    }

    interface SeriesCoverLookup {
        BookCovers.Request load(String title, String author, String isbn, String language,
                                BookMetadataHints hints, BookMetadataHints.CoverIdentity identity,
                                boolean allowNetwork, BookCovers.Callback callback);
    }

    private interface Route {}

    private static final class BookRoute implements Route {
        final Book book;
        final SeriesRoute parent;
        WorkChoices choices;
        String selectedLanguage;
        boolean loadingChoices;
        SeriesOrder.Result series;
        String annotation;
        String ratingFailure;
        String editionFailure;
        boolean seriesLoading;
        boolean seriesRefreshPending;
        boolean ratingCheckedOnline;
        boolean ratingRetriedAfterDescription;
        String checkedCoverIsbn;
        boolean descriptionOpen;
        int scrollY;

        BookRoute(Book book, WorkChoices choices, SeriesRoute parent) {
            this.book = book;
            this.choices = choices;
            this.parent = parent;
        }

        boolean collection() {
            return !choices.collectionContents.isEmpty() || WorkIdentity.of("", book).collection
                    || COLLECTION_NOTE.matcher(book.title).find()
                    || (choices.displayTitle != null && COLLECTION_NOTE.matcher(choices.displayTitle).find())
                    || (series != null && series.current != null
                    && series.current.kind == SeriesOrder.Kind.COLLECTION);
        }

        boolean unverifiedEdition() {
            return !collection() && (choices.unverifiedEdition
                    || "edition".equals(BookRatings.blockedReason(book, choices.isbn)));
        }

        String title() {
            String localized = collection() ? "" : SeriesOrder.localizedBookTitle(book, choices.isbn);
            return localized.isEmpty() ? catalogTitle() : localized;
        }

        String catalogTitle() {
            String supplied = choices.displayTitle;
            return cleanTitle(supplied == null || supplied.trim().isEmpty() ? book.title : supplied);
        }

        LanguageChoice language() {
            if (choices.languages.size() == 1) return choices.languages.get(0);
            for (LanguageChoice choice : choices.languages) {
                if (choice.language.equals(selectedLanguage)) return choice;
            }
            return null;
        }
    }

    private static final class SeriesRoute implements Route {
        final BookRoute anchor;
        int first;
        int top;

        SeriesRoute(BookRoute anchor) {
            this.anchor = anchor;
        }
    }

    private final Activity activity;
    private final Appearance appearance;
    private final SeriesLookup seriesLookup;
    private final AnnotationLookup annotationLookup;
    private final NumberEditor numberEditor;
    private final RatingLookup ratingLookup;
    private final Consumer<String> openAuthor;
    private final BiConsumer<Book, MainActivity.Format> download;
    private final boolean needsMetadata;
    private final Runnable refreshMetadata;
    private final SeriesCoverLookup seriesCoverLookup;
    private Screen active;
    private SeriesChoices seriesChoices;
    private BiConsumer<Book, Consumer<String>> coverIsbnLookup;
    private EditionLookup editionLookup;

    BookCardDialog(Activity activity, Appearance appearance, SeriesLookup seriesLookup,
                   AnnotationLookup annotationLookup, NumberEditor numberEditor, RatingLookup ratingLookup,
                   Consumer<String> openAuthor, BiConsumer<Book, MainActivity.Format> download,
                   boolean needsMetadata, Runnable refreshMetadata) {
        this(activity, appearance, seriesLookup, annotationLookup, numberEditor, ratingLookup, openAuthor,
                download, needsMetadata, refreshMetadata,
                (title, author, isbn, language, hints, identity, online, callback) -> BookCovers.get(activity)
                        .load(title, author, isbn, language, hints, identity, online, callback));
    }

    BookCardDialog(Activity activity, Appearance appearance, SeriesLookup seriesLookup,
                   AnnotationLookup annotationLookup, NumberEditor numberEditor, RatingLookup ratingLookup,
                   Consumer<String> openAuthor, BiConsumer<Book, MainActivity.Format> download,
                   boolean needsMetadata, Runnable refreshMetadata, SeriesCoverLookup seriesCoverLookup) {
        this.activity = activity;
        this.appearance = appearance;
        this.seriesLookup = seriesLookup;
        this.annotationLookup = annotationLookup;
        this.numberEditor = numberEditor;
        this.ratingLookup = ratingLookup;
        this.openAuthor = openAuthor;
        this.download = download;
        this.needsMetadata = needsMetadata;
        this.refreshMetadata = refreshMetadata;
        this.seriesCoverLookup = seriesCoverLookup;
    }

    void setSeriesChoices(SeriesChoices choices) {
        seriesChoices = choices;
    }

    void setCoverIsbnLookup(BiConsumer<Book, Consumer<String>> lookup) {
        coverIsbnLookup = lookup;
    }

    void setEditionLookup(EditionLookup lookup) {
        editionLookup = lookup;
    }

    void show(Book anchor, WorkChoices choices) {
        close();
        reveal(new BookRoute(anchor, choices, null));
    }

    private WorkChoices singleBook(Book book) {
        String format = BookMedia.extension(book.file);
        List<DownloadChoice> text = new ArrayList<>();
        DownloadChoice audio = null;
        if (BookMedia.audio(book)) {
            audio = new DownloadChoice(text(R.string.book_audio_book), format, book.size,
                    () -> download.accept(book, MainActivity.Format.ORIGINAL));
        } else if (BookMedia.convertible(book)) {
            text.add(new DownloadChoice("EPUB", "epub", 0, () -> download.accept(book, MainActivity.Format.EPUB)));
            text.add(new DownloadChoice("FB2", "fb2", book.size, () -> download.accept(book, MainActivity.Format.FB2)));
            text.add(new DownloadChoice("TXT", "txt", 0, () -> download.accept(book, MainActivity.Format.TXT)));
        } else {
            text.add(new DownloadChoice(format.isEmpty() ? text(R.string.book_original_file) : format.toUpperCase(Locale.ROOT),
                    format, book.size, () -> download.accept(book, MainActivity.Format.ORIGINAL)));
        }
        return new WorkChoices(book.title, Collections.singletonList(new LanguageChoice(
                book.language, text, audio, null)), "");
    }

    void close() {
        dismissActive();
    }

    private void openSeries(BookRoute book) {
        SeriesRoute parent = book.parent;
        if (parent != null && seriesTitle(parent.anchor.book, parent.anchor.series)
                .equalsIgnoreCase(seriesTitle(book.book, book.series))) {
            reveal(parent);
            return;
        }
        reveal(new SeriesRoute(book));
    }

    private void back() {
        if (active == null) return;
        Route route = active.route;
        if (route instanceof SeriesRoute) reveal(((SeriesRoute) route).anchor);
        else {
            SeriesRoute parent = ((BookRoute) route).parent;
            if (parent == null) close();
            else reveal(parent);
        }
    }

    private void dismissActive() {
        Screen old = active;
        active = null;
        if (old != null) old.dismiss();
    }

    private void reveal(Route route) {
        dismissActive();
        Screen screen = route instanceof BookRoute
                ? new Card((BookRoute) route) : new BookSeriesScreen((SeriesRoute) route);
        active = screen;
        screen.show();
    }

    private void follow(BookRoute anchor, Book to) {
        if (!(active instanceof BookSeriesScreen)) return;
        if (anchor.book.sameBook(to)) {
            back();
            return;
        }
        BookRoute route = new BookRoute(to, singleBook(to), (SeriesRoute) active.route);
        route.loadingChoices = seriesChoices != null;
        reveal(route);
        if (seriesChoices == null) return;
        seriesChoices.load(to, choices -> {
            route.loadingChoices = false;
            if (choices != null && (!choices.languages.isEmpty() || !choices.collections.isEmpty())) {
                route.choices = choices;
            }
            if (active instanceof Card && active.route == route) ((Card) active).renderChoices();
        });
    }

    private void lookupSeries(BookRoute route, boolean refresh) {
        if (route.seriesLoading) {
            route.seriesRefreshPending |= refresh;
            return;
        }
        if (!refresh && route.series != null) return;
        route.seriesLoading = true;
        seriesLookup.load(route.book, result -> {
            route.seriesLoading = false;
            if (result != null) route.series = result;
            boolean visible = false;
            if (active instanceof Card && active.route == route) {
                Card card = (Card) active;
                card.updateSeries();
                card.updateChoiceLabels();
                visible = true;
            } else if (active instanceof BookSeriesScreen && ((BookSeriesScreen) active).anchor == route) {
                BookSeriesScreen series = (BookSeriesScreen) active;
                if (result == null) {
                    series.setMessage(text(R.string.book_error_series_load));
                } else {
                    series.render();
                    series.restoreScroll();
                }
                visible = true;
            }
            boolean pending = route.seriesRefreshPending;
            route.seriesRefreshPending = false;
            if (pending && visible) lookupSeries(route, true);
        });
    }

    private abstract class Screen {
        final Route route;
        final Dialog dialog;
        final LinearLayout page;
        Dialog child;

        Screen(Route route) {
            this.route = route;
            dialog = new Dialog(activity, appearance.theme);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCanceledOnTouchOutside(false);
            page = column();
            page.setBackgroundColor(appearance.background);
            Window window = dialog.getWindow();
            if (window != null) window.setBackgroundDrawable(new ColorDrawable(appearance.background));
            if (Build.VERSION.SDK_INT >= 30 && window != null) {
                window.setDecorFitsSystemWindows(false);
                page.setOnApplyWindowInsetsListener((view, insets) -> {
                    Insets bounds = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    view.setPadding(bounds.left, bounds.top, bounds.right, bounds.bottom);
                    return insets;
                });
            }
            dialog.setContentView(page);
            dialog.setOnCancelListener(ignored -> {
                if (active == this) back();
            });
        }

        final void show() {
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) window.setLayout(-1, -1);
            start();
        }

        final void dismiss() {
            stop();
            if (child != null) child.dismiss();
            dialog.dismiss();
        }

        final void showChild(Dialog child) {
            if (this.child != null && this.child != child) this.child.dismiss();
            this.child = child;
            child.setOnDismissListener(ignored -> {
                if (this.child == child) this.child = null;
            });
            child.show();
        }

        abstract void start();
        abstract void stop();
    }

    private final class Card extends Screen {
        final BookRoute bookRoute;
        final Book book;
        final ScrollView scroll;
        final ImageView cover;
        final TextView titleView;
        final TextView media;
        final TextView downloadButton;
        final TextView otherFormats;
        final TextView downloadHint;
        final TextView languages;
        final TextView formats;
        final LinearLayout collections;
        final LinearLayout ratingButton;
        final TextView ratingScore;
        final TextView ratingSource;
        final TextView ratingError;
        final TextView seriesPosition;
        final TextView seriesTitle;
        final TextView next;
        final LinearLayout annotationToggle;
        final ImageView annotationArrow;
        final LinearLayout annotationRow;
        final TextView annotationText;
        final TextView annotationAction;

        BookCovers.Request coverRequest;
        String coverTitle;
        String coverIsbn;
        Runnable cancelRating;
        Runnable cancelAnnotation;
        CatalogDb.Rating rating;
        int coverGeneration;
        int ratingGeneration;
        int annotationGeneration;
        boolean ratingLoading;

        private boolean editionLoading;
        private Runnable cancelEdition;
        private int editionGeneration;

        Card(BookRoute route) {
            super(route);
            bookRoute = route;
            book = route.book;
            page.addView(toolbar(text(R.string.book_book)));

            scroll = new ScrollView(activity);
            scroll.setFillViewport(false);
            scroll.setClipToPadding(false);
            scroll.setPadding(dp(16), dp(4), dp(16), dp(20));
            LinearLayout body = column();
            scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
            page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

            LinearLayout hero = row();
            hero.setGravity(Gravity.CENTER_VERTICAL);
            hero.setBackground(appearance.hero(dp(23), dp(1)));
            hero.setPadding(dp(14), dp(16), dp(14), dp(16));
            cover = cover();
            cover.setBackground(shape(appearance.heroEnd, 8, appearance.heroLine));
            LinearLayout.LayoutParams imageSpace = new LinearLayout.LayoutParams(dp(76), dp(108));
            imageSpace.setMarginEnd(dp(14));
            hero.addView(cover, imageSpace);

            LinearLayout identity = column();
            titleView = headline("", 25, appearance.heroInk);
            accessibilityHeading(titleView);
            titleView.setLetterSpacing(-0.035f);
            identity.addView(titleView, new LinearLayout.LayoutParams(-1, -2));
            if (!book.authors.isEmpty()) {
                TextView authors = label(String.join(", ", book.authors), 14, appearance.heroInk, true);
                authors.setMinHeight(dp(48));
                authors.setGravity(Gravity.CENTER_VERTICAL);
                authors.setContentDescription(text(R.string.book_author_books_a11y, String.join(", ", book.authors)));
                action(authors, 10, this::chooseAuthor);
                identity.addView(authors, new LinearLayout.LayoutParams(-1, -2));
            }
            media = label("", 13, appearance.heroMuted, false);
            identity.addView(media, new LinearLayout.LayoutParams(-1, -2));
            hero.addView(identity, new LinearLayout.LayoutParams(0, -2, 1));
            body.addView(hero, new LinearLayout.LayoutParams(-1, -2));

            ratingButton = column();
            ratingButton.setMinimumHeight(dp(48));
            ratingButton.setPadding(dp(12), dp(5), dp(12), dp(5));
            ratingButton.setGravity(Gravity.CENTER_VERTICAL);
            ratingScore = label(text(R.string.book_rating_checking), 14, appearance.accent, true);
            ratingScore.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ratingSource = label("", 12, appearance.muted, false);
            ratingSource.setVisibility(View.GONE);
            ratingButton.addView(ratingScore);
            ratingButton.addView(ratingSource);
            action(ratingButton, 9, () -> loadRating(true));
            add(body, ratingButton, 7);
            ratingError = label("", 12, appearance.muted, false);
            ratingError.setVisibility(View.GONE);
            add(body, ratingError, 2);

            LinearLayout footer = column();
            footer.setPadding(dp(16), dp(8), dp(16), dp(10));
            footer.setBackgroundColor(appearance.card);
            downloadHint = label("", 12, appearance.muted, false);
            downloadHint.setMaxLines(2);
            downloadHint.setEllipsize(android.text.TextUtils.TruncateAt.END);
            add(footer, downloadHint, 0);
            downloadButton = label("", 16, appearance.buttonInk, true);
            downloadButton.setGravity(Gravity.CENTER);
            downloadButton.setPadding(dp(14), dp(10), dp(14), dp(10));
            downloadButton.setMinHeight(dp(50));
            downloadButton.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.buttonRipple),
                    shape(appearance.accent, 18, 0), null));
            downloadButton.setFocusable(true);
            accessibilityButton(downloadButton);
            downloadButton.setOnClickListener(view -> {
                if (bookRoute.loadingChoices) return;
                LanguageChoice selected = bookRoute.language();
                if (selected != null && selected.openSaved != null
                        && bookRoute.choices.collections.isEmpty()) selected.openSaved.run();
                else download();
            });
            LinearLayout actions = row();
            actions.setGravity(Gravity.CENTER_VERTICAL);
            actions.addView(downloadButton, new LinearLayout.LayoutParams(0, -2, 1));
            otherFormats = label(text(R.string.book_formats), 14, appearance.accent, true);
            otherFormats.setGravity(Gravity.CENTER);
            otherFormats.setMinHeight(dp(48));
            otherFormats.setPadding(dp(12), 0, dp(7), 0);
            action(otherFormats, 12, this::download);
            accessibilityButton(otherFormats);
            LinearLayout.LayoutParams secondary = new LinearLayout.LayoutParams(-2, -2);
            secondary.setMarginStart(dp(8));
            actions.addView(otherFormats, secondary);
            add(footer, actions, 5);
            divider(page);
            page.addView(footer, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout facts = column();
            facts.setPadding(dp(12), dp(3), dp(12), dp(3));
            facts.setBackground(shape(appearance.card, 16, appearance.surfaceOutline));
            languages = fact(facts, text(R.string.book_direct_file_languages), "", 0);
            View languageCell = (View) languages.getParent();
            languageCell.setForeground(new RippleDrawable(ColorStateList.valueOf(appearance.ripple), null,
                    shape(Color.WHITE, 14, 0)));
            languageCell.setOnClickListener(view -> chooseLanguage(null));
            accessibilityButton(languageCell);
            divider(facts);
            formats = fact(facts, text(R.string.book_formats), "", 0);
            String genre = primaryGenre(book.genre);
            if (!"—".equals(genre)) {
                divider(facts);
                fact(facts, text(R.string.book_genre), genre, 0);
            }
            add(body, facts, 7);

            LinearLayout sections = column();
            add(body, sections, 17);
            collections = column();
            sections.addView(collections, new LinearLayout.LayoutParams(-1, -2));
            boolean hasSeries = !book.series.isEmpty() || SeriesOrder.isKnownSeries(book);
            LinearLayout seriesLine = row();
            seriesLine.setGravity(Gravity.CENTER_VERTICAL);
            seriesLine.setMinimumHeight(dp(62));
            seriesLine.setPadding(dp(2), dp(10), dp(5), dp(10));
            LinearLayout seriesCopy = column();
            seriesPosition = label(text(R.string.book_series), 13, appearance.muted, false);
            seriesTitle = label("", 16, appearance.ink, true);
            next = label("", 13, appearance.accent, false);
            next.setVisibility(View.GONE);
            seriesCopy.addView(seriesPosition);
            add(seriesCopy, seriesTitle, 4);
            add(seriesCopy, next, 2);
            seriesLine.addView(seriesCopy, new LinearLayout.LayoutParams(0, -2, 1));
            seriesLine.addView(symbol(R.drawable.ic_ui_next, appearance.ink));
            action(seriesLine, 8, () -> openSeries(bookRoute));
            if (hasSeries) {
                divider(sections);
                sections.addView(seriesLine, new LinearLayout.LayoutParams(-1, -2));
            }

            annotationToggle = row();
            LinearLayout disclosure = annotationToggle;
            disclosure.setGravity(Gravity.CENTER_VERTICAL);
            disclosure.setMinimumHeight(dp(52));
            disclosure.setPadding(dp(2), dp(6), dp(5), dp(6));
            disclosure.addView(label(text(R.string.book_description), 16, appearance.ink, true), new LinearLayout.LayoutParams(0, -2, 1));
            annotationArrow = symbol(R.drawable.ic_ui_next, appearance.ink);
            disclosure.addView(annotationArrow);
            action(disclosure, 8, () -> toggleDescription(disclosure));
            annotationRow = row();
            annotationRow.setGravity(Gravity.CENTER_VERTICAL);
            annotationRow.setPadding(dp(2), 0, 0, dp(9));
            annotationText = label("", 14, appearance.ink, false);
            annotationText.setLineSpacing(dp(4), 1);
            annotationRow.addView(annotationText, new LinearLayout.LayoutParams(0, -2, 1));
            annotationAction = label("", 13, appearance.accent, true);
            annotationAction.setGravity(Gravity.CENTER);
            annotationAction.setMinHeight(dp(48));
            annotationAction.setPadding(dp(12), 0, dp(3), 0);
            annotationRow.addView(annotationAction, new LinearLayout.LayoutParams(-2, -2));
            divider(sections);
            sections.addView(disclosure, new LinearLayout.LayoutParams(-1, -2));
            sections.addView(annotationRow, new LinearLayout.LayoutParams(-1, -2));
            openDescriptionState(disclosure);
            updateChoiceLabels();
            updateSeries();
        }

        @Override void start() {
            loadRating(false);
            loadCover();
            if (bookRoute.series == null && hasSeries()) {
                scroll.postDelayed(() -> {
                    if (active == this) lookupSeries(bookRoute, false);
                }, 160);
            }
            if (bookRoute.descriptionOpen) {
                if (bookRoute.annotation != null) showAnnotation(null);
                else loadAnnotation();
            }
            if (bookRoute.scrollY > 0) scroll.post(() -> scroll.scrollTo(0, bookRoute.scrollY));
        }

        @Override void stop() {
            bookRoute.scrollY = scroll.getScrollY();
            stopAnnotation();
            stopRating();
            editionGeneration++;
            if (cancelEdition != null) cancelEdition.run();
            cancelEdition = null;
            editionLoading = false;
            coverGeneration++;
            if (coverRequest != null) coverRequest.cancel();
        }

        void renderChoices() {
            updateChoiceLabels();
            loadCover();
        }

        private void updateChoiceLabels() {
            titleView.setText(bookRoute.title());
            LanguageChoice selected = bookRoute.loadingChoices ? null : bookRoute.language();
            List<String> metadata = new ArrayList<>();
            if (bookRoute.collection()) metadata.add(text(R.string.book_collection));
            if (selected != null && selected.audio != null) {
                metadata.add(selected.text.isEmpty() ? text(R.string.book_audio_book) : text(R.string.book_text_and_audio));
            }
            media.setText(String.join(" · ", metadata));
            media.setVisibility(metadata.isEmpty() ? View.GONE : View.VISIBLE);

            boolean saved = selected != null && selected.openSaved != null;
            boolean downloadable = selected != null && selected.downloadable();
            boolean hasLanguages = !bookRoute.choices.languages.isEmpty() && !bookRoute.loadingChoices;
            boolean hasCollections = !bookRoute.choices.collections.isEmpty() && !bookRoute.loadingChoices;
            boolean openSaved = saved && !hasCollections;
            boolean unverified = bookRoute.unverifiedEdition();
            String downloadLabel = bookRoute.collection() ? text(R.string.book_download_collection)
                    : hasCollections && !hasLanguages && bookRoute.choices.collections.size() == 1
                    ? text(R.string.book_download_collection)
                    : hasCollections ? text(R.string.book_choose_edition)
                    : unverified ? text(R.string.book_view_file_options) : text(R.string.book_download_book);
            String buttonLabel = downloadLabel;
            String buttonDescription = downloadLabel;
            if (openSaved) {
                buttonLabel = bookRoute.collection() ? text(R.string.book_open_collection)
                        : unverified ? text(R.string.book_open_saved_file) : text(R.string.book_open_book);
                buttonDescription = bookRoute.collection() ? text(R.string.book_open_saved_collection)
                        : unverified ? text(R.string.book_open_saved_file) : text(R.string.book_open_saved_book);
            }
            if (bookRoute.loadingChoices) {
                buttonLabel = text(R.string.book_loading_editions);
                buttonDescription = buttonLabel;
            } else if (selected != null && !hasCollections) {
                buttonDescription += ", " + selected.name();
            }
            boolean canProceed = hasCollections || (hasLanguages && (selected == null || saved || downloadable));
            if (!canProceed && !bookRoute.loadingChoices) {
                buttonLabel = text(R.string.book_no_download);
                buttonDescription = buttonLabel;
            }
            String hint = bookRoute.loadingChoices ? "" : openSaved ? text(R.string.book_already_on_shelf)
                    : unverified && hasLanguages ? text(R.string.book_file_edition_unknown)
                    : hasCollections ? text(hasLanguages
                        ? R.string.book_choose_book_or_collection : R.string.book_only_collections_available)
                    : selected != null && downloadable ? selected.name() + " · " + downloadFormats(selected)
                    : canProceed ? text(R.string.book_choose_language_then_format) : "";
            downloadHint.setText(hint);
            downloadHint.setVisibility(hint.isEmpty() ? View.GONE : View.VISIBLE);
            downloadButton.setText(buttonLabel);
            downloadButton.setEnabled(canProceed);
            downloadButton.setAlpha(canProceed ? 1f : .65f);
            downloadButton.setContentDescription(buttonDescription);
            otherFormats.setVisibility(openSaved && downloadable ? View.VISIBLE : View.GONE);
            updateLanguageFact(selected);
            if (selected != null) formats.setText(downloadFormats(selected));
            else if (hasCollections && !hasLanguages) formats.setText(text(R.string.book_formats_in_collection));
            else formats.setText(hasLanguages ? text(R.string.book_pick_language) : "—");
            updateCollections();
        }

        private void updateLanguageFact(LanguageChoice selected) {
            Set<String> names = new LinkedHashSet<>();
            List<LanguageChoice> choices = bookRoute.choices.languages;
            boolean selectable = !bookRoute.loadingChoices && choices.size() > 1;
            if (!bookRoute.loadingChoices) {
                for (LanguageChoice choice : choices) {
                    names.add(choice.name() + (choice == selected && choices.size() > 1 ? " ✓" : ""));
                }
            }
            String label = names.isEmpty() && !bookRoute.loadingChoices
                    && !bookRoute.choices.collections.isEmpty() ? text(R.string.book_languages_in_collection)
                    : names.isEmpty() ? "—" : String.join(" · ", names);
            languages.setText(selectable ? label + "  ›" : label);
            View cell = (View) languages.getParent();
            cell.setClickable(selectable);
            cell.setFocusable(selectable);
            cell.setContentDescription(selectable ? text(R.string.book_a11y_file_languages, label) : null);
        }

        private void updateCollections() {
            collections.removeAllViews();
            if (bookRoute.loadingChoices) return;
            if (!bookRoute.choices.collectionContents.isEmpty()) {
                divider(collections);
                addCollectionHeading(text(R.string.book_collection_contents));
                TextView contents = label(bookRoute.choices.collectionContents, 14, appearance.muted, false);
                contents.setPadding(dp(2), dp(5), dp(5), dp(12));
                collections.addView(contents, new LinearLayout.LayoutParams(-1, -2));
            }
            if (bookRoute.choices.collections.isEmpty()) return;
            divider(collections);
            addCollectionHeading(text(R.string.book_available_in_collections));
            for (CollectionChoice edition : bookRoute.choices.collections) {
                LinearLayout line = row();
                line.setGravity(Gravity.CENTER_VERTICAL);
                line.setMinimumHeight(dp(60));
                line.setPadding(dp(2), dp(7), dp(5), dp(9));
                LinearLayout copy = column();
                copy.addView(label(edition.title, 15, appearance.ink, true));
                String detail = edition.choice.name()
                        + (edition.contents.isEmpty() ? "" : " · " + edition.contents);
                add(copy, label(detail, 13, appearance.muted, false), 3);
                line.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
                line.addView(symbol(R.drawable.ic_ui_next, appearance.ink));
                line.setContentDescription(text(R.string.book_a11y_collection_options, edition.title, detail));
                accessibilityButton(line);
                action(line, 8, () -> showFormats(edition.choice, edition));
                collections.addView(line, new LinearLayout.LayoutParams(-1, -2));
            }
        }

        private void addCollectionHeading(String title) {
            TextView heading = label(title, 16, appearance.ink, true);
            heading.setPadding(dp(2), dp(9), 0, dp(4));
            accessibilityHeading(heading);
            collections.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        }

        private String downloadFormats(LanguageChoice selected) {
            Set<String> available = new LinkedHashSet<>();
            for (DownloadChoice choice : selected.text) available.add(choice.displayFormat());
            if (selected.audio != null) {
                String audio = selected.audio.extension;
                available.add(audio.isEmpty() ? text(R.string.book_audio) : audio.toUpperCase(Locale.ROOT));
            }
            available.remove("");
            return available.isEmpty() ? "—" : String.join(" · ", available);
        }

        private void loadCover() {
            String title = bookRoute.collection() ? book.title : bookRoute.catalogTitle();
            String isbn = bookRoute.checkedCoverIsbn == null ? bookRoute.choices.isbn : bookRoute.checkedCoverIsbn;
            if (isbn == null) isbn = "";
            if (title.equals(coverTitle) && isbn.equals(coverIsbn)) return;
            coverTitle = title;
            coverIsbn = isbn;
            if (coverRequest != null) coverRequest.cancel();
            cover.setImageDrawable(null);
            int request = ++coverGeneration;
            BookMetadataHints hints = BookMetadataHints.forBook(book, isbn);
            BookMetadataHints.CoverIdentity identity = BookMetadataHints.cover(book, isbn, null);
            coverRequest = seriesCoverLookup.load(title, book.author, isbn, book.language,
                    hints, identity, true, bitmap -> {
                        if (active == this && request == coverGeneration && bitmap != null) cover.setImageBitmap(bitmap);
                    });
        }

        private void chooseAuthor() {
            if (book.authors.size() == 1) {
                openAuthor(book.authors.get(0));
                return;
            }
            String[] authors = book.authors.toArray(new String[0]);
            showChild(new AlertDialog.Builder(activity).setTitle(text(R.string.book_author_books))
                    .setItems(authors, (picker, choice) -> openAuthor(authors[choice]))
                    .setNegativeButton(text(R.string.book_cancel), null).create());
        }

        private void openAuthor(String author) {
            if (active != this) return;
            close();
            openAuthor.accept(author);
        }

        private void chooseLanguage(Runnable afterSelection) {
            List<LanguageChoice> choices = bookRoute.choices.languages;
            if (bookRoute.loadingChoices || choices.size() < 2 || active != this) return;
            String[] names = new String[choices.size()];
            for (int index = 0; index < choices.size(); index++) {
                names[index] = choices.get(index).name();
            }
            showChild(new AlertDialog.Builder(activity).setTitle(text(R.string.book_download_language))
                    .setSingleChoiceItems(names, choices.indexOf(bookRoute.language()), (picker, index) -> {
                        picker.dismiss();
                        if (active != this) return;
                        bookRoute.selectedLanguage = choices.get(index).language;
                        updateChoiceLabels();
                        if (afterSelection != null) afterSelection.run();
                    }).setNegativeButton(text(R.string.book_cancel), null).create());
        }

        private void download() {
            if (bookRoute.loadingChoices || active != this) return;
            if (!bookRoute.choices.collections.isEmpty()) {
                if (bookRoute.choices.languages.isEmpty() && bookRoute.choices.collections.size() == 1) {
                    CollectionChoice only = bookRoute.choices.collections.get(0);
                    showFormats(only.choice, only);
                } else chooseEdition();
                return;
            }
            LanguageChoice selected = bookRoute.language();
            if (selected == null) {
                chooseLanguage(() -> showFormats(bookRoute.language(), null));
                return;
            }
            showFormats(selected, null);
        }

        private void chooseEdition() {
            if (bookRoute.loadingChoices || active != this) return;
            List<LanguageChoice> languages = bookRoute.choices.languages;
            List<CollectionChoice> editions = bookRoute.choices.collections;
            if (languages.isEmpty() && editions.isEmpty()) return;

            ScrollView scroll = new SheetScrollView();
            LinearLayout options = column();
            options.setPaddingRelative(dp(24), dp(4), dp(24), dp(4));
            if (!languages.isEmpty()) {
                addEditionHeading(options, bookRoute.unverifiedEdition()
                        ? R.string.book_edition_group_unverified : R.string.book_edition_group_standalone);
                for (int index = 0; index < languages.size(); index++) {
                    if (index > 0) divider(options);
                    LanguageChoice language = languages.get(index);
                    addEditionOption(options, language.name(),
                            language.downloadable() ? downloadFormats(language) : "", "", () -> {
                                bookRoute.selectedLanguage = language.language;
                                updateChoiceLabels();
                                showFormats(language, null);
                            });
                }
            }
            if (!editions.isEmpty()) {
                if (!languages.isEmpty()) divider(options);
                addEditionHeading(options, R.string.book_available_in_collections);
                for (int index = 0; index < editions.size(); index++) {
                    if (index > 0) divider(options);
                    CollectionChoice edition = editions.get(index);
                    addEditionOption(options, edition.title, edition.choice.name(), edition.contents,
                            () -> showFormats(edition.choice, edition));
                }
            }
            scroll.addView(options, new ScrollView.LayoutParams(-1, -2));
            showChild(new AlertDialog.Builder(activity).setTitle(text(R.string.book_edition_to_download))
                    .setView(scroll).setNegativeButton(text(R.string.book_cancel), null).create());
        }

        private void addEditionHeading(LinearLayout options, int title) {
            TextView heading = label(text(title), 13, appearance.accent, true);
            heading.setPadding(0, dp(11), 0, dp(3));
            accessibilityHeading(heading);
            options.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        }

        private void addEditionOption(LinearLayout options, String title, String detail,
                                      String contents, Runnable onClick) {
            LinearLayout line = row();
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setMinimumHeight(dp(52));
            line.setPadding(0, dp(8), 0, dp(8));
            LinearLayout copy = column();
            copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            copy.addView(label(title, 16, appearance.ink, true));
            if (!detail.isEmpty()) add(copy, label(detail, 13, appearance.muted, false), 2);
            if (!contents.isEmpty()) add(copy, label(contents, 13, appearance.muted, false), 4);
            LinearLayout.LayoutParams copySpace = new LinearLayout.LayoutParams(0, -2, 1);
            copySpace.setMarginEnd(dp(8));
            line.addView(copy, copySpace);
            line.addView(symbol(R.drawable.ic_ui_next, appearance.accent));
            line.setContentDescription(title + (detail.isEmpty() ? "" : ", " + detail)
                    + (contents.isEmpty() ? "" : ", " + contents));
            accessibilityButton(line);
            action(line, 8, () -> {
                if (active == this) onClick.run();
            });
            options.addView(line, new LinearLayout.LayoutParams(-1, -2));
        }

        private void showFormats(LanguageChoice selected, CollectionChoice edition) {
            if (active != this || selected == null || (!selected.downloadable() && selected.openSaved == null)) {
                return;
            }
            boolean collection = edition != null || bookRoute.collection();
            boolean unverified = !collection && bookRoute.unverifiedEdition();
            List<DownloadChoice> text = new ArrayList<>(selected.text);
            text.sort((left, right) -> Boolean.compare(!"EPUB".equals(left.displayFormat()),
                    !"EPUB".equals(right.displayFormat())));
            Dialog sheet = new Dialog(activity, appearance.theme);
            sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
            sheet.setCanceledOnTouchOutside(true);
            LinearLayout panel = column();
            GradientDrawable panelBackground = shape(appearance.card, 0, appearance.surfaceOutline);
            float round = dp(26);
            panelBackground.setCornerRadii(new float[]{round, round, round, round, 0, 0, 0, 0});
            panel.setBackground(panelBackground);
            panel.setPadding(dp(20), dp(10), dp(20), dp(14));

            View handle = new View(activity);
            handle.setBackground(shape(appearance.outline, 4, 0));
            LinearLayout.LayoutParams grip = new LinearLayout.LayoutParams(dp(31), dp(4));
            grip.gravity = Gravity.CENTER_HORIZONTAL;
            panel.addView(handle, grip);

            LinearLayout heading = row();
            heading.setGravity(Gravity.CENTER_VERTICAL);
            heading.addView(headline(text(collection ? R.string.book_download_collection
                    : unverified ? R.string.book_view_file_options : R.string.book_download), 25, appearance.ink),
                    new LinearLayout.LayoutParams(0, -2, 1));
            heading.addView(icon(R.drawable.ic_ui_close, text(R.string.book_close), sheet::dismiss, true),
                    new LinearLayout.LayoutParams(dp(48), dp(48)));
            add(panel, heading, 8);

            ScrollView content = new SheetScrollView();
            LinearLayout fileList = column();
            String title = edition == null ? bookRoute.title() : edition.title;
            fileList.addView(label(title, 14, appearance.muted, false));
            boolean hasCollections = !bookRoute.choices.collections.isEmpty();
            boolean switchLanguage = !hasCollections && bookRoute.choices.languages.size() > 1;
            TextView selectedLanguage = label(selected.name(), 14, switchLanguage ? appearance.accent : appearance.ink, true);
            selectedLanguage.setGravity(Gravity.CENTER_VERTICAL);
            if (switchLanguage) {
                selectedLanguage.setMinHeight(dp(48));
                selectedLanguage.setContentDescription(text(R.string.book_a11y_download_change_language, selected.name()));
                action(selectedLanguage, 8, () -> chooseLanguage(() -> showFormats(bookRoute.language(), null)));
                accessibilityButton(selectedLanguage);
            }
            add(fileList, selectedLanguage, 4);
            if (hasCollections && bookRoute.choices.languages.size() + bookRoute.choices.collections.size() > 1) {
                TextView otherEdition = label(text(R.string.book_change_download_edition), 14, appearance.accent, true);
                otherEdition.setGravity(Gravity.CENTER_VERTICAL);
                otherEdition.setMinHeight(dp(48));
                action(otherEdition, 8, this::chooseEdition);
                accessibilityButton(otherEdition);
                add(fileList, otherEdition, 4);
            }
            if (unverified) add(fileList, label(text(R.string.book_file_edition_unknown), 13, appearance.muted, false), 2);
            if (collection) {
                add(fileList, label(text(R.string.book_download_entire_collection), 13, appearance.muted, false), 2);
                String contents = edition == null ? bookRoute.choices.collectionContents : edition.contents;
                if (!contents.isEmpty()) add(fileList, label(contents, 13, appearance.muted, false), 4);
            }
            if (selected.openSaved != null) {
                TextView open = label(text(collection ? R.string.book_open_saved_collection
                        : unverified ? R.string.book_open_saved_file : R.string.book_open_saved_book),
                        15, appearance.accent, true);
                open.setGravity(Gravity.CENTER_VERTICAL);
                open.setMinHeight(dp(48));
                action(open, 8, () -> {
                    sheet.dismiss();
                    selected.openSaved.run();
                });
                accessibilityButton(open);
                add(fileList, open, 9);
            }
            Consumer<DownloadChoice> onChoice = choice -> {
                if (unverified) confirmUnverifiedDownload(choice, selected);
                else choose(choice);
            };
            if (!text.isEmpty()) addChoiceGroup(fileList, text(R.string.book_text), text, onChoice);
            if (selected.audio != null) addChoiceGroup(fileList, text(R.string.book_audio),
                    Collections.singletonList(selected.audio), onChoice);
            content.addView(fileList, new ScrollView.LayoutParams(-1, -2));
            add(panel, content, 6);

            Window window = sheet.getWindow();
            if (window == null) return;
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.6f);
            window.setGravity(Gravity.BOTTOM);
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                panel.setOnApplyWindowInsetsListener((view, insets) -> {
                    Insets bounds = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    view.setPadding(dp(20) + bounds.left, dp(10), dp(20) + bounds.right, dp(14) + bounds.bottom);
                    return insets;
                });
            }
            sheet.setContentView(panel);
            showChild(sheet);
            window.setLayout(-1, -2);
        }

        private void addChoiceGroup(LinearLayout content, String name, List<DownloadChoice> choices,
                                    Consumer<DownloadChoice> onChoice) {
            TextView title = label(name, 13, appearance.muted, true);
            accessibilityHeading(title);
            add(content, title, 13);
            for (int index = 0; index < choices.size(); index++) {
                if (index > 0) divider(content);
                DownloadChoice choice = choices.get(index);
                LinearLayout line = row();
                line.setGravity(Gravity.CENTER_VERTICAL);
                line.setMinimumHeight(dp(58));
                line.setPadding(dp(5), dp(7), dp(7), dp(7));
                LinearLayout copy = column();
                String format = choice.displayFormat();
                String formatName = format.isEmpty() ? choice.label : format;
                copy.addView(label(formatName, 15, appearance.ink, true));
                String size = choice.bytes > 0 ? sizeLabel(choice.bytes) : "";
                if (!size.isEmpty()) add(copy, label(size, 13, appearance.muted, false), 2);
                line.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
                line.addView(marker("↓", 21, appearance.accent));
                line.setContentDescription(size.isEmpty()
                        ? text(R.string.book_a11y_download_format, formatName)
                        : text(R.string.book_a11y_download_format_size, formatName, size));
                action(line, 8, () -> onChoice.accept(choice));
                accessibilityButton(line);
                content.addView(line, new LinearLayout.LayoutParams(-1, -2));
            }
        }

        private void confirmUnverifiedDownload(DownloadChoice choice, LanguageChoice selected) {
            if (active != this) return;
            Runnable backToFormats = () -> showFormats(selected, null);
            AlertDialog warning = new AlertDialog.Builder(activity)
                    .setTitle(text(R.string.book_unverified_edition_title))
                    .setMessage(text(R.string.book_file_edition_unknown))
                    .setNegativeButton(text(R.string.book_back), (ignored, which) -> backToFormats.run())
                    .setPositiveButton(text(R.string.book_download_file_anyway), (ignored, which) -> choose(choice))
                    .create();
            warning.setOnCancelListener(ignored -> backToFormats.run());
            showChild(warning);
        }

        private void choose(DownloadChoice choice) {
            if (active != this) return;
            close();
            choice.action.run();
        }

        private boolean hasSeries() {
            return !book.series.isEmpty() || SeriesOrder.isKnownSeries(book);
        }

        private void updateSeries() {
            SeriesOrder.Result result = bookRoute.series;
            seriesTitle.setText(seriesTitle(book, result));
            BigDecimal position = bookRoute.collection() ? null : book.seriesPosition;
            if (result != null && result.current != null) {
                position = result.current.kind == SeriesOrder.Kind.BOOK ? result.current.position : null;
            }
            seriesPosition.setText(position == null ? text(R.string.series_book_list) : text(R.string.book_series_position, displayNumber(position)));
            String value = result == null || result.next == null ? "" : text(R.string.book_series_next, result.next.title);
            next.setText(value);
            next.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
        }

        private void toggleDescription(View toggle) {
            bookRoute.descriptionOpen = !bookRoute.descriptionOpen;
            openDescriptionState(toggle);
            if (!bookRoute.descriptionOpen) stopAnnotation();
            else if (bookRoute.annotation == null) loadAnnotation();
            else showAnnotation(null);
        }

        private void openDescriptionState(View toggle) {
            boolean open = bookRoute.descriptionOpen;
            toggle.setContentDescription(open ? text(R.string.book_description_expanded) : text(R.string.book_description_collapsed));
            annotationArrow.setRotation(open ? 90 : 0);
            annotationRow.setVisibility(open ? View.VISIBLE : View.GONE);
        }

        private void loadAnnotation() {
            stopAnnotation();
            int generation = ++annotationGeneration;
            annotationText.setTextIsSelectable(false);
            annotationText.setTextColor(appearance.muted);
            annotationText.setText(text(R.string.book_desc_searching));
            annotationAction.setVisibility(View.VISIBLE);
            annotationAction.setText(text(R.string.book_cancel_loading));
            action(annotationAction, 8, () -> {
                stopAnnotation();
                showAnnotation(text(R.string.book_description_cancelled));
            });
            cancelAnnotation = annotationLookup.load(book, phase -> {
                if (active != this || generation != annotationGeneration || phase == null) return;
                if (phase.equals(text(R.string.book_desc_searching))
                        || phase.equals(text(R.string.book_desc_downloading))
                        || phase.equals(text(R.string.book_desc_reading))
                        || phase.equals(text(R.string.book_desc_waiting))) {
                    annotationText.setText(phase);
                }
            }, (value, error) -> {
                if (active != this || generation != annotationGeneration) return;
                cancelAnnotation = null;
                bookRoute.annotation = value;
                showAnnotation(error);
                refreshCoverIsbn(true);
                if (value != null && !value.startsWith(text(R.string.annotation_work_preview) + "\n\n")) {
                    recheckRatingAfterDescription();
                    if (hasSeries()) lookupSeries(bookRoute, true);
                }
            });
        }

        private void showAnnotation(String error) {
            String value = bookRoute.annotation;
            boolean present = value != null && !value.isEmpty();
            boolean retry = value == null;
            annotationText.setTextIsSelectable(present);
            annotationText.setTextColor(present ? appearance.ink : appearance.muted);
            boolean cancelled = text(R.string.book_description_cancelled).equals(error);
            String empty = !retry ? text(R.string.book_description_not_found)
                    : cancelled ? text(R.string.book_description_cancelled)
                    : text(R.string.book_rar_description).equals(error) ? text(R.string.book_rar_description) : text(R.string.book_description_error);
            annotationText.setText(present ? value : empty);
            annotationAction.setVisibility(retry ? View.VISIBLE : View.GONE);
            if (retry) {
                annotationAction.setText(text(R.string.book_retry));
                action(annotationAction, 8, this::loadAnnotation);
            }
        }

        private void stopAnnotation() {
            annotationGeneration++;
            if (cancelAnnotation != null) cancelAnnotation.run();
            cancelAnnotation = null;
        }

        private void loadRating(boolean fetch) {
            if (ratingLoading) return;
            ratingLoading = true;
            int request = ++ratingGeneration;
            String progress = fetch ? text(R.string.book_rating_searching) : text(R.string.book_rating_checking);
            ratingButton.setEnabled(false);
            ratingButton.setContentDescription(progress);
            ratingScore.setText(progress);
            ratingSource.setVisibility(View.GONE);
            ratingError.setVisibility(View.GONE);
            Runnable cancellation = ratingLookup.load(book, fetch, (value, error) -> {
                if (active != this || request != ratingGeneration) return;
                ratingLoading = false;
                cancelRating = null;
                rating = value;
                if (fetch) {
                    bookRoute.ratingCheckedOnline = true;
                    bookRoute.ratingFailure = error;
                } else if (value == null && error == null && !bookRoute.ratingCheckedOnline
                        && mayFindRating()) {
                    loadRating(true);
                    return;
                }
                boolean missing = value == null || value.score == null;
                String failure = error == null && !fetch && missing ? bookRoute.ratingFailure : error;
                renderRating(failure);
                if (fetch) refreshCoverIsbn(false);
                recheckRatingAfterDescription();
            });
            if (request == ratingGeneration && ratingLoading) cancelRating = cancellation;
        }

        private void refreshCoverIsbn(boolean retryRating) {
            if (coverIsbnLookup == null || !bookRoute.collection()) return;
            coverIsbnLookup.accept(book, isbn -> {
                if (active != this || isbn == null || isbn.isEmpty() || isbn.equals(coverIsbn)) return;
                bookRoute.checkedCoverIsbn = isbn;
                loadCover();
                if (retryRating && !ratingLoading && (rating == null || rating.score == null)) loadRating(true);
            });
        }

        private boolean mayFindRating() {
            return !book.author.trim().isEmpty()
                    || (bookRoute.choices.isbn != null && !bookRoute.choices.isbn.trim().isEmpty());
        }

        private void recheckRatingAfterDescription() {
            if (ratingLoading || editionLoading || bookRoute.annotation == null || bookRoute.annotation.isEmpty()
                    || bookRoute.annotation.startsWith(text(R.string.annotation_work_preview) + "\n\n")
                    || bookRoute.ratingRetriedAfterDescription) return;
            if (rating != null && "edition".equals(rating.provider)) {
                bookRoute.ratingRetriedAfterDescription = true;
                loadRating(true);
            }
        }

        private void renderRating(String error) {
            CatalogDb.Rating value = rating;
            String caption = null;
            ratingButton.setEnabled(!editionLoading);
            ratingSource.setVisibility(View.GONE);
            if (editionLoading) {
                ratingScore.setText(text(R.string.series_edition_checking));
                ratingButton.setContentDescription(text(R.string.series_edition_checking));
                ratingError.setVisibility(View.GONE);
                return;
            }
            ratingScore.setTextColor(value != null && value.score != null ? appearance.rating : appearance.accent);
            if (value != null && value.score != null) {
                boolean fivePointScale = fivePointScale(value);
                ratingScore.setText("★ " + ratingScore(value, fivePointScale) + " ↗");
                ratingSource.setText(provider(value) + " · " + voteCount(value.votes));
                ratingSource.setVisibility(View.VISIBLE);
                ratingButton.setContentDescription(ratingLabel(value));
                ratingButton.setOnClickListener(view -> openRatingSource(activity, value));
            } else {
                String name;
                boolean clarify = value != null && "edition".equals(value.provider) && editionLookup != null;
                boolean retry = true;
                if (error != null && !clarify) {
                    name = text(R.string.book_rating_unavailable);
                } else if (value == null && !bookRoute.ratingCheckedOnline) {
                    name = text(R.string.book_find_rating);
                    retry = false;
                } else if (value != null && "edition".equals(value.provider)) {
                    name = clarify ? text(R.string.book_identify_edition) : text(R.string.book_edition_rating_not_found);
                    if (clarify) {
                        caption = bookRoute.editionFailure == null
                                ? text(R.string.series_edition_explanation) : bookRoute.editionFailure;
                        retry = false;
                    }
                } else if (value != null && ("collection".equals(value.provider)
                        || BookRatings.NO_COLLECTION_MATCH.equals(value.provider))) {
                    name = text(R.string.book_collection_rating_not_found);
                } else {
                    name = text(R.string.book_rating_not_found);
                }
                ratingScore.setText(name);
                ratingButton.setOnClickListener(view -> {
                    if (clarify) identifyEdition();
                    else loadRating(true);
                });
                if (retry) ratingSource.setText(text(R.string.book_retry));
                ratingSource.setVisibility(retry ? View.VISIBLE : View.GONE);
                ratingButton.setContentDescription(retry ? text(R.string.book_rating_retry_a11y, name) : name);
            }
            ratingError.setText(caption);
            ratingError.setVisibility(caption == null ? View.GONE : View.VISIBLE);
        }

        private void identifyEdition() {
            if (editionLoading || editionLookup == null) return;
            bookRoute.editionFailure = null;
            editionLoading = true;
            int request = ++editionGeneration;
            renderRating(null);
            Runnable cancellation = editionLookup.load(book, (identified, error) -> {
                if (active != this || request != editionGeneration) return;
                editionLoading = false;
                cancelEdition = null;
                if (!identified) {
                    bookRoute.editionFailure = error == null ? text(R.string.series_edition_unconfirmed) : error;
                    renderRating(null);
                    return;
                }
                loadRating(true);
                if (hasSeries()) lookupSeries(bookRoute, true);
                // If the old screen showed only a work-level preview, re-read for this now identified edition.
                if (bookRoute.annotation != null
                        && bookRoute.annotation.startsWith(text(R.string.annotation_work_preview) + "\n\n")) {
                    bookRoute.annotation = null;
                    if (bookRoute.descriptionOpen) loadAnnotation();
                }
                if (seriesChoices != null) seriesChoices.load(book, choices -> {
                    if (active != this || request != editionGeneration || choices == null) return;
                    if (!choices.languages.isEmpty() || !choices.collections.isEmpty()) {
                        bookRoute.choices = choices;
                        renderChoices();
                    }
                });
            });
            if (editionLoading && request == editionGeneration) cancelEdition = cancellation;
        }

        private void stopRating() {
            ratingGeneration++;
            ratingLoading = false;
            if (cancelRating != null) cancelRating.run();
            cancelRating = null;
        }
    }

    private final class BookSeriesScreen extends Screen {
        final SeriesRoute seriesRoute;
        final BookRoute anchor;
        final ListView list;
        final SeriesAdapter adapter;
        final LinearLayout heading;
        final TextView title;
        final TextView subtitle;
        final TextView message;
        final TextView menuButton;
        final FrameLayout stack;
        final List<BookCovers.Request> coverRequests = new ArrayList<>();
        PopupMenu actions;

        BookSeriesScreen(SeriesRoute route) {
            super(route);
            seriesRoute = route;
            anchor = route.anchor;
            LinearLayout toolbar = toolbar(text(R.string.book_series));
            menuButton = label("⋮", 23, appearance.accent, true);
            menuButton.setGravity(Gravity.CENTER);
            menuButton.setContentDescription(text(R.string.book_series_actions));
            action(menuButton, 15, this::showActions);
            toolbar.addView(menuButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
            page.addView(toolbar);

            list = new ListView(activity);
            list.setDivider(null);
            list.setPadding(dp(20), dp(5), dp(20), dp(20));
            list.setClipToPadding(false);
            list.setDrawSelectorOnTop(true);
            heading = column();
            LinearLayout hero = row();
            hero.setMinimumHeight(dp(114));
            hero.setGravity(Gravity.CENTER_VERTICAL);
            hero.setPadding(dp(16), dp(16), dp(13), dp(16));
            hero.setBackground(shape(appearance.card, 22, appearance.surfaceOutline));
            LinearLayout names = column();
            title = headline(seriesTitle(anchor.book, anchor.series), 29, appearance.ink);
            names.addView(title);
            subtitle = label("", 13, appearance.muted, false);
            add(names, subtitle, 6);
            hero.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
            stack = new FrameLayout(activity);
            stack.setVisibility(View.GONE);
            stack.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            LinearLayout.LayoutParams art = new LinearLayout.LayoutParams(dp(98), dp(81));
            art.setMarginStart(dp(8));
            hero.addView(stack, art);
            heading.addView(hero, new LinearLayout.LayoutParams(-1, -2));

            message = label("", 13, appearance.muted, false);
            add(heading, message, 8);
            heading.addView(new View(activity), new LinearLayout.LayoutParams(-1, dp(12)));
            list.addHeaderView(heading, null, false);
            adapter = new SeriesAdapter();
            list.setAdapter(adapter);
            list.setRecyclerListener(view -> {
                if (view.getTag() instanceof SeriesCell) ((SeriesCell) view.getTag()).cancel();
            });
            list.setOnItemClickListener((parent, view, position, id) -> {
                int row = position - list.getHeaderViewsCount();
                if (row < 0 || row >= adapter.getCount()) return;
                SeriesOrder.Group group = adapter.getItem(row).group;
                if (group != null) follow(anchor, group.primary);
            });
            page.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        }

        @Override void start() {
            if (anchor.series != null) render();
            else {
                setMessage(text(R.string.book_loading_series));
                lookupSeries(anchor, false);
            }
            restoreScroll();
        }

        @Override void stop() {
            seriesRoute.first = list.getFirstVisiblePosition();
            View first = list.getChildAt(0);
            seriesRoute.top = first == null ? 0 : first.getTop() - list.getPaddingTop();
            clearStack();
            for (int index = 0; index < list.getChildCount(); index++) {
                Object tag = list.getChildAt(index).getTag();
                if (tag instanceof SeriesCell) ((SeriesCell) tag).cancel();
            }
            if (actions != null) actions.dismiss();
        }

        private void restoreScroll() {
            if (seriesRoute.first != 0 || seriesRoute.top != 0) {
                list.setSelectionFromTop(seriesRoute.first, seriesRoute.top);
            }
        }

        private void refresh() {
            if (anchor.series == null) setMessage(text(R.string.book_loading_series));
            lookupSeries(anchor, true);
        }

        private void render() {
            SeriesOrder.Result result = anchor.series;
            int count = result.numbered.size() + result.unnumbered.size();
            title.setText(seriesTitle(anchor.book, result));
            String author = anchor.book.author;
            String countLabel = UiLanguage.quantity(R.plurals.book_series_count, count, formatCount(count));
            subtitle.setText(author.isEmpty() ? countLabel : author + " · " + countLabel);
            SeriesOrder.Group current = result.current;
            boolean currentBook = current != null && current.kind == SeriesOrder.Kind.BOOK;
            menuButton.setVisibility(currentBook || needsMetadata ? View.VISIBLE : View.GONE);
            if (count == 0) {
                setMessage(text(R.string.book_no_series_books));
            } else if (currentBook && current.ambiguousEdition && current.position == null) {
                setMessage(text(R.string.book_edition_position_unconfirmed));
            } else setMessage(null);
            adapter.show(result);
            renderStack(result);
        }

        private void setMessage(String value) {
            message.setText(value);
            message.setVisibility(value == null ? View.GONE : View.VISIBLE);
        }

        private void clearStack() {
            for (BookCovers.Request request : coverRequests) request.cancel();
            coverRequests.clear();
        }

        private void renderStack(SeriesOrder.Result result) {
            clearStack();
            stack.removeAllViews();
            List<SeriesOrder.Group> groups = new ArrayList<>(2);
            addToStack(groups, result.numbered);
            addToStack(groups, result.unnumbered);
            stack.setVisibility(groups.isEmpty() ? View.GONE : View.VISIBLE);
            for (int i = groups.size() - 1; i >= 0; i--) {
                SeriesOrder.Group group = groups.get(i);
                ImageView cover = cover();
                FrameLayout.LayoutParams art = new FrameLayout.LayoutParams(dp(48), dp(68), Gravity.CENTER);
                if (groups.size() > 1) {
                    cover.setRotation(i == 0 ? -8 : 10);
                    cover.setTranslationX(dp(i == 0 ? 13 : -12));
                }
                stack.addView(cover, art);
                BookCovers.Request request = loadSeriesCover(group, bitmap -> {
                    if (active == this && bitmap != null) cover.setImageBitmap(bitmap);
                });
                coverRequests.add(request);
            }
        }

        private BookCovers.Request loadSeriesCover(SeriesOrder.Group group, BookCovers.Callback callback) {
            Book book = group.primary;
            boolean sameEdition = anchor.book.sameBook(book);
            String isbn = sameEdition ? anchor.choices.isbn : "";
            String title = sameEdition ? anchor.catalogTitle() : cleanTitle(group.title);
            if (title.isEmpty()) title = cleanTitle(book.title);
            BookMetadataHints hints = BookMetadataHints.forSeriesGroup(group, isbn);
            return seriesCoverLookup.load(title, book.author, isbn, book.language, hints,
                    BookMetadataHints.cover(book, isbn, null), true, callback);
        }

        private void addToStack(List<SeriesOrder.Group> selected, List<SeriesOrder.Group> candidates) {
            for (SeriesOrder.Group group : candidates) {
                if (selected.size() >= 2) return;
                selected.add(group);
            }
        }

        private void showActions() {
            PopupMenu menu = new PopupMenu(activity, menuButton, Gravity.END);
            actions = menu;
            menu.setOnDismissListener(dismissed -> {
                if (actions == dismissed) actions = null;
            });
            SeriesOrder.Group group = anchor.series == null ? null : anchor.series.current;
            if (group != null && group.kind == SeriesOrder.Kind.BOOK) {
                menu.getMenu().add(0, 1, 0, text(R.string.book_set_book_number));
                if (group.editions.size() > 1) menu.getMenu().add(0, 2, 1, text(R.string.book_editions));
            }
            if (needsMetadata) menu.getMenu().add(0, 3, 2, text(R.string.book_update_order));
            if (anchor.series == null) menu.getMenu().add(0, 4, 3, text(R.string.book_retry_loading));
            menu.setOnMenuItemClickListener(item -> {
                if (active != this) return false;
                switch (item.getItemId()) {
                    case 1: editNumber(); return true;
                    case 2: editions(group); return true;
                    case 3: close(); refreshMetadata.run(); return true;
                    case 4: refresh(); return true;
                    default: return false;
                }
            });
            menu.show();
        }

        private void editNumber() {
            EditText input = new EditText(activity);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            input.setTextColor(appearance.ink);
            input.setHint(text(R.string.book_book_number_example));
            BigDecimal current = anchor.series == null || anchor.series.current == null
                    ? anchor.book.seriesPosition : anchor.series.current.position;
            if (current != null) input.setText(displayNumber(current));
            input.setSelectAllOnFocus(true);
            LinearLayout body = column();
            body.setPadding(dp(22), 0, dp(22), dp(4));
            body.addView(input, new LinearLayout.LayoutParams(-1, -2));
            AlertDialog editor = new AlertDialog.Builder(activity)
                    .setTitle(text(R.string.book_book_number)).setView(body)
                    .setNeutralButton(text(R.string.book_reset), (window, which) -> saveNumber(null))
                    .setNegativeButton(text(R.string.book_cancel), null).setPositiveButton(text(R.string.book_save), null).create();
            showChild(editor);
            editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                BigDecimal number = BookDetailsStore.parseNumber(input.getText().toString());
                if (number == null) {
                    input.setError(text(R.string.book_number_positive));
                    return;
                }
                editor.dismiss();
                saveNumber(number);
            });
        }

        private void saveNumber(BigDecimal number) {
            numberEditor.save(anchor.book, number, confirmed -> {
                if (active != this) return;
                if (confirmed) refresh();
                else Toast.makeText(activity, text(R.string.book_number_save_error), Toast.LENGTH_SHORT).show();
            });
        }

        private void editions(SeriesOrder.Group group) {
            String[] titles = new String[group.editions.size()];
            for (int index = 0; index < titles.length; index++) {
                Book edition = group.editions.get(index);
                String format = BookMedia.extension(edition.file).toUpperCase(Locale.ROOT);
                String details = edition.size > 0 ? sizeLabel(edition.size) : "";
                String info = (format + (format.isEmpty() || details.isEmpty() ? "" : " · ") + details).trim();
                titles[index] = edition.title + (info.isEmpty() ? "" : "\n" + info)
                        + (anchor.book.sameBook(edition) ? " · " + text(R.string.book_current_edition) : "");
            }
            showChild(new AlertDialog.Builder(activity).setTitle(group.title)
                    .setItems(titles, (picker, index) -> {
                        if (active == this) follow(anchor, group.editions.get(index));
                    }).setNegativeButton(text(R.string.book_cancel), null).create());
        }

        private final class SeriesAdapter extends BaseAdapter {
            final List<SeriesRow> rows = new ArrayList<>();

            void show(SeriesOrder.Result result) {
                rows.clear();
                addGroup(result.numbered, null);
                addGroup(result.unnumbered, text(R.string.book_order_unspecified));
                notifyDataSetChanged();
            }

            private void addGroup(List<SeriesOrder.Group> groups, String title) {
                if (groups.isEmpty()) return;
                if (title != null) rows.add(new SeriesRow(null, title));
                for (SeriesOrder.Group group : groups) rows.add(new SeriesRow(group, null));
            }

            @Override public int getCount() { return rows.size(); }
            @Override public SeriesRow getItem(int position) { return rows.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public int getViewTypeCount() { return 2; }
            @Override public int getItemViewType(int position) { return getItem(position).group == null ? 0 : 1; }
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) { return getItem(position).group != null; }

            @Override public View getView(int position, View recycled, ViewGroup parent) {
                SeriesRow entry = getItem(position);
                if (entry.group == null) {
                    TextView label = recycled instanceof TextView
                            ? (TextView) recycled : label("", 13, appearance.muted, true);
                    label.setText(entry.heading);
                    label.setPadding(dp(4), dp(13), dp(4), dp(2));
                    accessibilityHeading(label);
                    return label;
                }

                LinearLayout holder;
                SeriesCell cell;
                if (recycled instanceof LinearLayout) {
                    holder = (LinearLayout) recycled;
                    cell = (SeriesCell) holder.getTag();
                } else {
                    holder = column();
                    holder.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
                    LinearLayout body = row();
                    body.setGravity(Gravity.CENTER_VERTICAL);
                    body.setMinimumHeight(dp(83));
                    body.setPadding(dp(4), dp(10), dp(5), dp(10));
                    TextView number = label("", 13, appearance.accent, true);
                    number.setGravity(Gravity.CENTER);
                    number.setMinWidth(dp(29));
                    number.setMinHeight(dp(29));
                    number.setPadding(dp(4), 0, dp(4), 0);
                    number.setBackground(shape(appearance.soft, 11, 0));
                    LinearLayout.LayoutParams positionSpace = new LinearLayout.LayoutParams(-2, -2);
                    positionSpace.setMarginEnd(dp(12));
                    body.addView(number, positionSpace);
                    ImageView cover = cover();
                    LinearLayout.LayoutParams image = new LinearLayout.LayoutParams(dp(44), dp(62));
                    image.setMarginEnd(dp(12));
                    body.addView(cover, image);

                    LinearLayout copy = column();
                    TextView title = label("", 16, appearance.ink, true);
                    TextView author = label("", 13, appearance.muted, false);
                    copy.addView(title);
                    add(copy, author, 3);
                    body.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
                    body.addView(symbol(R.drawable.ic_ui_next, appearance.ink));
                    holder.addView(body, new LinearLayout.LayoutParams(-1, -2));
                    divider(holder);
                    cell = new SeriesCell(number, cover, title, author);
                    holder.setTag(cell);
                }
                bindCell(holder, cell, entry.group);
                return holder;
            }

            private void bindCell(LinearLayout holder, SeriesCell cell, SeriesOrder.Group group) {
                Book book = group.primary;
                String position = group.position == null ? "" : displayNumber(group.position);
                cell.number.setText(position);
                cell.number.setVisibility(position.isEmpty() ? View.GONE : View.VISIBLE);
                cell.title.setText(cleanTitle(group.title));
                String note = BookMedia.audio(book) ? text(R.string.book_audio_book) : "";
                String caption = book.author + (book.author.isEmpty() || note.isEmpty() ? "" : " · ") + note;
                cell.author.setText(caption);
                cell.author.setVisibility(caption.isEmpty() ? View.GONE : View.VISIBLE);
                holder.setContentDescription((position.isEmpty() ? "" : text(R.string.book_series_book_position, position) + ", ")
                        + group.title + (caption.isEmpty() ? "" : ", " + caption));
                cell.cancel();
                cell.cover.setImageDrawable(null);
                int token = ++cell.generation;
                cell.request = loadSeriesCover(group, bitmap -> {
                    if (active == BookSeriesScreen.this && cell.generation == token && bitmap != null) {
                        cell.cover.setImageBitmap(bitmap);
                    }
                });
            }
        }
    }

    private static final class SeriesRow {
        final SeriesOrder.Group group;
        final String heading;

        SeriesRow(SeriesOrder.Group group, String heading) {
            this.group = group;
            this.heading = heading;
        }
    }

    private static final class SeriesCell {
        final TextView number;
        final ImageView cover;
        final TextView title;
        final TextView author;
        BookCovers.Request request;
        int generation;

        SeriesCell(TextView number, ImageView cover, TextView title, TextView author) {
            this.number = number;
            this.cover = cover;
            this.title = title;
            this.author = author;
        }

        void cancel() {
            generation++;
            if (request != null) request.cancel();
            request = null;
        }
    }

    private final class SheetScrollView extends ScrollView {
        SheetScrollView() {
            super(activity);
        }

        @Override protected void onMeasure(int width, int height) {
            int max = dp(Math.max(150, activity.getResources().getConfiguration().screenHeightDp * 63 / 100));
            int current = MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED
                    ? max : Math.min(max, MeasureSpec.getSize(height));
            super.onMeasure(width, MeasureSpec.makeMeasureSpec(current, MeasureSpec.AT_MOST));
        }
    }

    private static String cleanTitle(String title) {
        String clean = COLLECTION_NOTE.matcher(title).replaceFirst("").trim();
        return clean.isEmpty() ? title : clean;
    }

    private static String seriesTitle(Book book, SeriesOrder.Result result) {
        String title = SeriesOrder.localizedSeriesTitle(book);
        if (!title.isEmpty()) return title;
        title = cleanSeries(book.series);
        if (!title.isEmpty()) return title;
        if (result != null) {
            for (SeriesOrder.Group group : result.numbered) {
                title = cleanSeries(group.primary.series);
                if (!title.isEmpty()) return title;
            }
        }
        return text(R.string.book_series_books);
    }

    private static String cleanSeries(String title) {
        return SERIES_NOTE.matcher(title).replaceFirst("").trim();
    }

    private static String formatName(String label) {
        String value = label.trim();
        int note = value.indexOf('·');
        return note < 0 ? value : value.substring(0, note).trim();
    }

    private static String primaryGenre(String codes) {
        for (String genre : codes.split(":")) {
            String code = genre.trim();
            if (!code.isEmpty() && !"unknown".equalsIgnoreCase(code)) return FilterLabels.genre(code);
        }
        return "—";
    }

    private static String displayNumber(BigDecimal number) {
        String value = number.stripTrailingZeros().toPlainString();
        return value.replace('.', java.text.DecimalFormatSymbols.getInstance(UiLanguage.locale()).getDecimalSeparator());
    }

    private static String sizeLabel(long bytes) {
        if (bytes < 1024L * 1024) return text(R.string.book_size_kib, formatCount(Math.max(1, (bytes + 512) / 1024)));
        return text(R.string.book_size_mib, bytes / 1048576.0);
    }

    private static boolean isOpenLibrary(CatalogDb.Rating rating) {
        return rating.url != null && rating.url.startsWith("https://openlibrary.org/");
    }

    private static boolean fivePointScale(CatalogDb.Rating rating) {
        return isOpenLibrary(rating) || CollectionMetadata.LITRES.equals(rating.provider);
    }

    private static String provider(CatalogDb.Rating rating) {
        if (CollectionMetadata.LITRES.equals(rating.provider)) return "Литрес";
        return isOpenLibrary(rating) ? "Open Library" : text(R.string.book_fantlab);
    }

    private static String ratingScore(CatalogDb.Rating rating, boolean fivePointScale) {
        return String.format(UiLanguage.locale(), "%.2f/%s", fivePointScale ? rating.score / 2 : rating.score,
                fivePointScale ? "5" : "10");
    }

    private static String voteCount(long count) {
        // Android accepts an int for plural selection. Preserve the final two digits for large counts.
        int quantity = count > Integer.MAX_VALUE ? (int) (100 + count % 100) : (int) count;
        return UiLanguage.quantity(R.plurals.book_vote_count, quantity, formatCount(count));
    }

    private static String formatCount(long count) {
        return NumberFormat.getIntegerInstance(UiLanguage.locale()).format(count);
    }

    static String ratingLabel(CatalogDb.Rating rating) {
        if (rating == null || rating.score == null) return "";
        return provider(rating) + " · " + ratingScore(rating, fivePointScale(rating)) + " · " + voteCount(rating.votes);
    }

    static void openRatingSource(Activity activity, CatalogDb.Rating rating) {
        if (rating.url == null || rating.url.isEmpty()) return;
        Uri uri = Uri.parse(rating.url);
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || !("fantlab.ru".equals(host) || "openlibrary.org".equals(host)
                || (CollectionMetadata.LITRES.equals(rating.provider) && "www.litres.ru".equals(host)
                && uri.getPath() != null && uri.getPath().startsWith("/book/")))) return;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(activity, text(R.string.book_no_link_app), Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout toolbar(String title) {
        LinearLayout toolbar = row();
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setMinimumHeight(dp(60));
        toolbar.setPadding(dp(12), dp(4), dp(14), dp(4));
        toolbar.addView(icon(R.drawable.ic_ui_back, text(R.string.book_back), this::back, false),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView label = title.isEmpty() ? label("", 14, appearance.ink, false)
                : headline(title, 25, appearance.ink);
        toolbar.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        return toolbar;
    }

    private ImageView cover() {
        ImageView cover = new ImageView(activity);
        cover.setBackground(shape(appearance.raised, 8, 0));
        cover.setClipToOutline(true);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return cover;
    }

    private TextView fact(LinearLayout parent, String name, String value, int margin) {
        LinearLayout cell = row();
        cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.setBaselineAligned(false);
        cell.setMinimumHeight(dp(48));
        cell.setPadding(dp(2), dp(8), dp(2), dp(8));
        TextView caption = label(name, 13, appearance.muted, false);
        cell.addView(caption, new LinearLayout.LayoutParams(0, -2, 2));
        TextView text = label(value, 14, appearance.ink, true);
        text.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams data = new LinearLayout.LayoutParams(0, -2, 3);
        data.setMarginStart(dp(10));
        cell.addView(text, data);
        add(parent, cell, margin);
        return text;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        return new LinearLayout(activity);
    }

    private static void accessibilityButton(View view) {
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if (host.isClickable()) info.setClassName(android.widget.Button.class.getName());
            }
        });
    }

    private void add(LinearLayout parent, View child, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(marginTop);
        parent.addView(child, params);
    }

    private View divider(LinearLayout parent) {
        View line = new View(activity);
        line.setBackgroundColor(appearance.surfaceOutline);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
        return line;
    }

    private TextView label(String value, int sp, int color, boolean medium) {
        TextView text = new TextView(activity);
        text.setText(value);
        text.setTextSize(sp);
        text.setTextColor(color);
        if (medium) text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return text;
    }

    private TextView headline(String value, int sp, int color) {
        TextView title = label(value, sp, color, false);
        title.setTypeface(Appearance.serif());
        accessibilityHeading(title);
        return title;
    }

    private static void accessibilityHeading(View heading) {
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
    }

    private ImageButton icon(int drawable, String explanation, Runnable onClick, boolean raised) {
        ImageButton view = new ImageButton(activity);
        view.setImageResource(drawable);
        view.setImageTintList(ColorStateList.valueOf(appearance.accent));
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        view.setPadding(dp(12), dp(12), dp(12), dp(12));
        view.setContentDescription(explanation);
        int fill = raised ? appearance.raised : Color.TRANSPARENT;
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.ripple),
                shape(fill, 15, 0), shape(Color.WHITE, 15, 0)));
        view.setFocusable(true);
        view.setOnClickListener(clicked -> onClick.run());
        return view;
    }

    private ImageView symbol(int drawable, int tint) {
        ImageView view = new ImageView(activity);
        view.setImageResource(drawable);
        view.setImageTintList(ColorStateList.valueOf(tint));
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(25), dp(25)));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    private TextView marker(String text, int size, int color) {
        TextView marker = label(text, size, color, false);
        marker.setGravity(Gravity.CENTER);
        marker.setMinWidth(dp(26));
        marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return marker;
    }

    private void action(View view, int radius, Runnable action) {
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.ripple), null,
                shape(Color.WHITE, radius, 0)));
        view.setFocusable(true);
        view.setOnClickListener(clicked -> action.run());
    }

    private GradientDrawable shape(int fill, int radius, int border) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        if (border != 0) background.setStroke(dp(1), border);
        return background;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
