package ru.knigotor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Local downloads gallery. Artwork is read from the existing cover cache only. */
final class ShelfScreen {
    private static final int BATCH_SIZE = 36;
    private static final int[] FILTERS = {R.string.shelf_all, R.string.shelf_text, R.string.shelf_audio};

    private final Activity activity;
    private final Appearance appearance;
    private final BiConsumer<Uri, String> open;
    private final Runnable openCatalog;
    private final List<CoverSlot> covers = new ArrayList<>();
    private final Rect visible = new Rect();
    private final ViewTreeObserver.OnScrollChangedListener onScroll = this::scheduleCovers;
    private final ViewTreeObserver.OnGlobalLayoutListener onLayout = this::scheduleCovers;
    private final View.OnAttachStateChangeListener attachment = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) { observeLayout(); }
        @Override public void onViewDetachedFromWindow(View view) {
            if (view == body) close();
        }
    };

    private LinearLayout body;
    private LinearLayout chips;
    private LinearLayout shelfSearch;
    private EditText shelfSearchEditor;
    private LinearLayout grid;
    private ViewTreeObserver observer;
    private int filter;
    private int columns;
    private int limit = BATCH_SIZE;
    private boolean pendingCovers;
    private List<Entry> allEntries = java.util.Collections.emptyList();
    private String searchText = "";

    ShelfScreen(Activity activity, Appearance appearance, BiConsumer<Uri, String> open, Runnable openCatalog) {
        this.activity = activity;
        this.appearance = appearance;
        this.open = open;
        this.openCatalog = openCatalog;
    }

    void render(LinearLayout parent) {
        close();
        body = parent;
        allEntries = entries(ShelfFiles.items(activity));
        if (!allEntries.isEmpty()) buildSearch();
        else {
            searchText = "";
            filter = 0;
        }
        chips = new LinearLayout(activity);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams filterParams = new LinearLayout.LayoutParams(-1, -2);
        if (!allEntries.isEmpty()) filterParams.topMargin = dp(8);
        body.addView(chips, filterParams);
        grid = new LinearLayout(activity);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gallery = new LinearLayout.LayoutParams(-1, -2);
        gallery.topMargin = dp(9);
        body.addView(grid, gallery);
        body.addOnAttachStateChangeListener(attachment);
        if (body.isAttachedToWindow()) observeLayout();
        renderChips();
        renderGrid();
    }

    void close() {
        if (body != null) body.removeOnAttachStateChangeListener(attachment);
        if (observer != null && observer.isAlive()) {
            observer.removeOnScrollChangedListener(onScroll);
            observer.removeOnGlobalLayoutListener(onLayout);
        }
        observer = null;
        clearCovers();
        body = null;
        chips = null;
        shelfSearch = null;
        shelfSearchEditor = null;
        grid = null;
        pendingCovers = false;
    }

    private void observeLayout() {
        if (body == null || observer != null) return;
        observer = body.getViewTreeObserver();
        observer.addOnScrollChangedListener(onScroll);
        observer.addOnGlobalLayoutListener(onLayout);
        scheduleCovers();
    }

    private void buildSearch() {
        LinearLayout field = new LinearLayout(activity);
        shelfSearch = field;
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setMinimumHeight(dp(52));
        field.setPadding(dp(13), 0, dp(4), 0);
        field.setBackground(rounded(appearance.card, 17, appearance.surfaceOutline));
        ImageView searchIcon = new ImageView(activity);
        searchIcon.setImageResource(ru.knigotor.R.drawable.ic_ui_search);
        searchIcon.setColorFilter(appearance.accent);
        searchIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        field.addView(searchIcon, new LinearLayout.LayoutParams(dp(23), dp(23)));
        EditText search = new EditText(activity);
        shelfSearchEditor = search;
        search.setSingleLine(true);
        search.setTextSize(16);
        search.setPadding(dp(8), dp(6), dp(6), dp(6));
        search.setBackground(null);
        search.setHint(UiLanguage.text(R.string.shelf_search));
        search.setHintTextColor(appearance.muted);
        search.setTextColor(appearance.ink);
        search.setText(searchText);
        field.addView(search, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton clear = actionIcon(R.drawable.ic_ui_close, UiLanguage.text(R.string.shelf_search_clear));
        clear.setVisibility(searchText.isEmpty() ? View.GONE : View.VISIBLE);
        clear.setOnClickListener(v -> search.setText(""));
        field.addView(clear, new LinearLayout.LayoutParams(dp(48), dp(48)));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable value) {
                searchText = value.toString();
                clear.setVisibility(value.length() == 0 ? View.GONE : View.VISIBLE);
                limit = BATCH_SIZE;
                if (grid != null) renderGrid();
            }
        });
        field.setOnClickListener(view -> {
            if (search.requestFocus()) {
                InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
            }
        });
        body.addView(field, new LinearLayout.LayoutParams(-1, -2));
    }

    private void clearEmptyShelfControls() {
        if (!allEntries.isEmpty()) return;
        searchText = "";
        filter = 0;
        limit = BATCH_SIZE;
        if (shelfSearch == null) return;
        if (shelfSearchEditor != null && shelfSearchEditor.hasFocus()) {
            InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(shelfSearchEditor.getWindowToken(), 0);
            shelfSearchEditor.clearFocus();
        }
        body.removeView(shelfSearch);
        shelfSearch = null;
        shelfSearchEditor = null;
    }

    private ImageButton actionIcon(int drawable, String description) {
        ImageButton icon = new ImageButton(activity);
        icon.setImageResource(drawable);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setColorFilter(appearance.accent);
        icon.setContentDescription(description);
        icon.setPadding(dp(12), dp(12), dp(12), dp(12));
        icon.setBackground(ripple(appearance.background, 15, 0));
        return icon;
    }

    private void renderChips() {
        chips.removeAllViews();
        chips.setVisibility(allEntries.isEmpty() ? View.GONE : View.VISIBLE);
        for (int i = 0; i < FILTERS.length; i++) {
            int selectedFilter = i;
            boolean selected = i == filter;
            Button chip = button(UiLanguage.text(FILTERS[i]));
            chip.setTextColor(selected ? appearance.accent : appearance.ink);
            chip.setBackground(ripple(selected ? appearance.soft : appearance.background, 15,
                    selected ? 0 : appearance.surfaceOutline));
            chip.setSelected(selected);
            chip.setOnClickListener(view -> {
                if (filter == selectedFilter) return;
                filter = selectedFilter;
                limit = BATCH_SIZE;
                renderChips();
                renderGrid();
                chips.getChildAt(filter).requestFocus();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
            if (i != 0) params.setMarginStart(dp(7));
            chips.addView(chip, params);
        }
    }

    private int columnCount() {
        return activity.getResources().getConfiguration().screenWidthDp >= 540 ? 3 : 2;
    }

    private void renderGrid() {
        clearCovers();
        grid.removeAllViews();
        columns = columnCount();
        String query = UiCopy.searchKey(searchText);
        List<Entry> results = new ArrayList<>();
        for (Entry item : allEntries) {
            if (filter != 0 && item.audio() != (filter == 2)) continue;
            if (item.matches(query)) results.add(item);
        }
        if (results.isEmpty()) {
            empty(allEntries.isEmpty(), !query.isEmpty());
            return;
        }
        int shown = Math.min(limit, results.size());
        for (int first = 0; first < shown; first += columns) {
            LinearLayout row = new LinearLayout(activity);
            row.setBaselineAligned(false);
            for (int column = 0; column < columns; column++) {
                int index = first + column;
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
                if (column != 0) params.setMarginStart(dp(12));
                row.addView(index < shown ? tile(results.get(index)) : new Space(activity), params);
            }
            LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, -2);
            line.bottomMargin = dp(16);
            grid.addView(row, line);
        }
        if (shown < results.size()) {
            Button more = button(UiLanguage.text(R.string.shelf_more));
            more.setBackground(ripple(appearance.card, 15, appearance.surfaceOutline));
            more.setTextColor(appearance.accent);
            more.setOnClickListener(view -> {
                limit += BATCH_SIZE;
                renderGrid();
            });
            grid.addView(more, new LinearLayout.LayoutParams(-1, -2));
        }
        scheduleCovers();
    }

    private void empty(boolean allEmpty, boolean searching) {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(18), dp(24), dp(18), dp(24));
        panel.setBackground(rounded(appearance.card, 20, appearance.surfaceOutline));
        String message = allEmpty ? UiLanguage.text(R.string.shelf_empty)
                : searching ? UiLanguage.text(R.string.shelf_no_results)
                : filter == 2 ? UiLanguage.text(R.string.shelf_no_audio) : UiLanguage.text(R.string.shelf_no_text);
        TextView caption = text(message, 16, appearance.ink, true);
        caption.setGravity(Gravity.CENTER);
        panel.addView(caption);
        if (allEmpty) {
            TextView detail = text(UiLanguage.text(R.string.shelf_empty_detail), 14, appearance.muted, false);
            detail.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(-1, -2);
            detailParams.topMargin = dp(7);
            panel.addView(detail, detailParams);
            Button catalog = button(UiLanguage.text(R.string.shelf_find_book));
            catalog.setTextColor(appearance.buttonInk);
            catalog.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.buttonRipple),
                    rounded(appearance.accent, 22, 0), null));
            LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, -2);
            action.topMargin = dp(13);
            panel.addView(catalog, action);
            catalog.setOnClickListener(view -> openCatalog.run());
        }
        grid.addView(panel, new LinearLayout.LayoutParams(-1, -2));
    }

    private View tile(Entry entry) {
        LinearLayout tile = new LinearLayout(activity);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setForeground(new RippleDrawable(ColorStateList.valueOf(appearance.ripple), null,
                rounded(0xffffffff, 12, 0)));
        tile.setFocusable(true);
        tile.setContentDescription(UiLanguage.text(R.string.shelf_a11y_open, entry.title(), entry.format()));
        tile.setOnClickListener(view -> open(entry));
        tile.setOnLongClickListener(view -> {
            options(entry);
            return true;
        });
        tile.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_LONG_CLICK, UiLanguage.text(R.string.shelf_book_actions)));
            }
        });

        Poster poster = new Poster();
        poster.setBackground(rounded(appearance.soft, 12, appearance.surfaceOutline));
        poster.setClipToOutline(true);
        poster.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        CoverPlaceholder placeholder = new CoverPlaceholder(entry.audio());
        poster.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));
        ImageView cover = new ImageView(activity);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setVisibility(View.INVISIBLE);
        poster.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        tile.addView(poster, new LinearLayout.LayoutParams(-1, -2));
        ShelfFiles.Item item = entry.tracks.get(0);
        if (!item.coverTitle.isEmpty() && !item.author.isEmpty()) {
            covers.add(new CoverSlot(item, poster, cover, placeholder));
        }

        TextView name = text(entry.title(), 14, appearance.ink, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams title = new LinearLayout.LayoutParams(-1, -2);
        title.topMargin = dp(7);
        tile.addView(name, title);
        TextView type = text(entry.format(), 12, appearance.muted, false);
        type.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout actions = new LinearLayout(activity);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.addView(type, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton more = actionIcon(R.drawable.ic_ui_more, UiLanguage.text(R.string.shelf_a11y_actions, entry.title()));
        more.setOnClickListener(view -> options(entry));
        actions.addView(more, new LinearLayout.LayoutParams(dp(48), dp(48)));
        tile.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        return tile;
    }

    private void open(Entry entry) {
        if (entry.tracks.size() == 1) {
            openTrack(entry.tracks.get(0));
            return;
        }
        String[] tracks = new String[entry.tracks.size()];
        for (int i = 0; i < tracks.length; i++) tracks[i] = entry.tracks.get(i).displayName();
        new AlertDialog.Builder(activity).setTitle(entry.title())
                .setItems(tracks, (dialog, index) -> openTrack(entry.tracks.get(index)))
                .setNegativeButton(UiLanguage.text(R.string.shelf_close), null).show();
    }

    private void openTrack(ShelfFiles.Item item) {
        open.accept(item.uri, item.mime);
    }

    void openSaved(ShelfFiles.Item item) {
        if (!item.group.isEmpty()) {
            List<ShelfFiles.Item> tracks = new ArrayList<>();
            for (ShelfFiles.Item candidate : ShelfFiles.items(activity)) {
                if (item.group.equals(candidate.group)) tracks.add(candidate);
            }
            if (!tracks.isEmpty()) {
                open(entries(tracks).get(0));
                return;
            }
        }
        openTrack(item);
    }

    private void options(Entry entry) {
        new AlertDialog.Builder(activity).setTitle(entry.title())
                .setItems(new String[]{UiLanguage.text(R.string.shelf_open), UiLanguage.text(R.string.shelf_remove)}, (dialog, selected) -> {
                    if (selected == 0) open(entry);
                    else {
                        List<Uri> uris = new ArrayList<>();
                        for (ShelfFiles.Item item : entry.tracks) uris.add(item.uri);
                        ShelfFiles.forgetAll(activity, uris);
                        allEntries = entries(ShelfFiles.items(activity));
                        if (grid != null) {
                            clearEmptyShelfControls();
                            renderChips();
                            renderGrid();
                        }
                    }
                }).setNegativeButton(UiLanguage.text(R.string.shelf_cancel), null).show();
    }

    private void scheduleCovers() {
        LinearLayout current = body;
        if (current == null || pendingCovers) return;
        pendingCovers = true;
        current.postOnAnimation(() -> {
            if (current != body) return;
            pendingCovers = false;
            if (columns != columnCount()) {
                renderGrid();
                return;
            }
            for (CoverSlot slot : covers) {
                if (slot.poster.getGlobalVisibleRect(visible)) slot.load();
                else slot.unload();
            }
        });
    }

    private void clearCovers() {
        for (CoverSlot slot : covers) slot.unload();
        covers.clear();
    }

    private final class CoverSlot {
        final ShelfFiles.Item item;
        final Poster poster;
        final ImageView image;
        final View placeholder;
        BookCovers.Request request;
        boolean loaded;
        boolean missing;

        CoverSlot(ShelfFiles.Item item, Poster poster, ImageView image, View placeholder) {
            this.item = item;
            this.poster = poster;
            this.image = image;
            this.placeholder = placeholder;
        }

        void load() {
            if (loaded || missing || request != null) return;
            request = BookCovers.get(activity).load(item.coverTitle, item.author, "", item.language,
                    false, bitmap -> {
                        request = null;
                        if (bitmap == null) {
                            missing = true;
                            return;
                        }
                        loaded = true;
                        image.setImageBitmap(bitmap);
                        image.setVisibility(View.VISIBLE);
                        placeholder.setVisibility(View.INVISIBLE);
                    });
        }

        void unload() {
            if (request != null) {
                request.cancel();
                request = null;
            }
            if (!loaded) return;
            loaded = false;
            image.setImageDrawable(null);
            image.setVisibility(View.INVISIBLE);
            placeholder.setVisibility(View.VISIBLE);
        }
    }

    private static List<Entry> entries(List<ShelfFiles.Item> items) {
        Map<String, Entry> grouped = new LinkedHashMap<>();
        for (ShelfFiles.Item item : items) {
            String key = item.group.isEmpty() ? "file:" + item.uri : "group:" + item.group;
            grouped.computeIfAbsent(key, ignored -> new Entry()).tracks.add(item);
        }
        List<Entry> result = new ArrayList<>(grouped.values());
        for (Entry entry : result) entry.tracks.sort(Comparator.comparingInt(item -> item.track));
        return result;
    }

    private static final class Entry {
        final List<ShelfFiles.Item> tracks = new ArrayList<>();

        boolean audio() { return tracks.get(0).audio(); }

        boolean matches(String query) {
            if (query.isEmpty()) return true;
            String title = title();
            for (ShelfFiles.Item track : tracks) {
                if (UiCopy.matchesAll(query, title + " " + track.coverTitle + " "
                        + track.author + " " + track.name)) return true;
            }
            return false;
        }

        String title() {
            ShelfFiles.Item first = tracks.get(0);
            if (!first.groupTitle.isEmpty()) return first.groupTitle;
            String extension = BookMedia.extension(first.name);
            if (!extension.isEmpty() && BookMedia.mime(extension).equals(first.mime)) {
                String stem = first.name.substring(0, first.name.length() - extension.length() - 1).trim();
                if (!stem.isEmpty()) return stem;
            }
            return first.displayName();
        }

        String format() {
            Set<String> formats = new LinkedHashSet<>();
            for (ShelfFiles.Item track : tracks) formats.add(formatName(track));
            String label = String.join(" / ", formats);
            return tracks.size() == 1 ? label : UiLanguage.text(R.string.shelf_tracks, label, tracks.size());
        }
    }

    private static String formatName(ShelfFiles.Item item) {
        String extension = BookMedia.extension(item.name);
        if (!extension.isEmpty() && BookMedia.mime(extension).equals(item.mime)) {
            return extension.toUpperCase(Locale.ROOT);
        }
        switch (item.mime) {
            case "audio/mpeg": return "MP3";
            case "audio/mp4": return "M4A / M4B";
            case "audio/flac": return "FLAC";
            case "audio/ogg": return "OGG";
            case "audio/wav": return "WAV";
            case "audio/aac": return "AAC";
            case "audio/x-ms-wma": return "WMA";
            case "application/epub+zip": return "EPUB";
            case "application/x-fictionbook+xml": return "FB2";
            case "application/pdf": return "PDF";
            case "application/x-mobipocket-ebook": return "MOBI";
            case "image/vnd.djvu": return "DjVu";
            case "text/plain": return "TXT";
            case "text/html": return "HTML";
            case "application/zip": return "ZIP";
            default: return item.audio() ? UiLanguage.text(R.string.shelf_audio) : UiLanguage.text(R.string.shelf_file);
        }
    }

    private final class Poster extends FrameLayout {
        Poster() { super(activity); }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = Math.round(width / 0.77f);
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }
    }

    private final class CoverPlaceholder extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path pages = new Path();
        private final RectF arc = new RectF(4, 4, 36, 38);
        private final boolean audio;

        CoverPlaceholder(boolean audio) {
            super(activity);
            this.audio = audio;
            paint.setColor(appearance.accent);
            paint.setStrokeWidth(2);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            pages.moveTo(20, 12);
            pages.cubicTo(15, 8, 8, 7, 4, 9);
            pages.lineTo(4, 31);
            pages.cubicTo(9, 29, 14, 30, 20, 34);
            pages.cubicTo(26, 30, 31, 29, 36, 31);
            pages.lineTo(36, 9);
            pages.cubicTo(31, 7, 25, 8, 20, 12);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float size = Math.min(dp(44), Math.min(getWidth(), getHeight()));
            canvas.save();
            canvas.translate((getWidth() - size) / 2, (getHeight() - size) / 2);
            canvas.scale(size / 40, size / 40);
            if (audio) {
                canvas.drawArc(arc, 180, 180, false, paint);
                canvas.drawRoundRect(4, 21, 12, 34, 3, 3, paint);
                canvas.drawRoundRect(28, 21, 36, 34, 3, 3, paint);
            } else {
                canvas.drawPath(pages, paint);
                canvas.drawLine(20, 12, 20, 34, paint);
            }
            canvas.restore();
        }
    }

    private Button button(String label) {
        Button button = new Button(activity);
        button.setText(label);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(13), dp(3), dp(13), dp(3));
        button.setStateListAnimator(null);
        return button;
    }

    private TextView text(String label, int size, int color, boolean medium) {
        TextView text = new TextView(activity);
        text.setText(label);
        text.setTextSize(size);
        text.setTextColor(color);
        if (medium) text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return text;
    }

    private GradientDrawable rounded(int color, int radius, int outline) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (outline != 0) shape.setStroke(dp(1), outline);
        return shape;
    }

    private RippleDrawable ripple(int color, int radius, int outline) {
        return new RippleDrawable(ColorStateList.valueOf(appearance.ripple), rounded(color, radius, outline), null);
    }

    private int dp(float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
