package ru.knigotor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import ru.knigotor.core.Fb2Converter;
import ru.knigotor.core.OpdsClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class OpdsActivity extends Activity {
    static final String EXTRA_SOURCE_ID = "ru.knigotor.opds.SOURCE_ID";

    private static final int SAVE_DOCUMENT = 1;
    private static final int MAX_CONVERSION_FB2 = 32 * 1024 * 1024;
    private static final String TEMP_PREFIX = "opds-export-";
    private static final Pattern HTTP_AUTH = Pattern.compile("\\b(401|403)\\b");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Appearance appearance;
    private URI startUri;
    private OpdsClient.Credentials credentials;
    private String sourceName;
    private Page page;
    private Job working;
    private Export pendingExport;
    private AlertDialog details;

    private TextView title;
    private TextView sourceLine;
    private Button searchButton;
    private Button reloadButton;
    private LinearLayout statusStrip;
    private TextView statusText;
    private ProgressBar progress;
    private Button statusAction;
    private TextView empty;
    private ListView list;
    private FeedAdapter adapter;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(UiLanguage.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        appearance = Appearance.resolve(this);
        setTheme(appearance.themeResource());
        super.onCreate(state);
        SourceRegistry registry = SourceRegistry.get(this);
        SourceRegistry.Source source = registry.find(getIntent().getStringExtra(EXTRA_SOURCE_ID));
        sourceName = source == null ? UiLanguage.text(R.string.opds_catalog) : nonBlank(source.name, UiLanguage.text(R.string.opds_catalog));
        buildView();
        // The outstanding document picker result can arrive before any catalog job completes.
        // This file was already downloaded, so saving it must not depend on the catalog still working.
        restoreExport(state);
        if (pendingExport != null) return;
        if (source == null || !source.opds()) {
            status(UiLanguage.text(R.string.source_disconnected), true, false, null, null);
            reloadButton.setEnabled(false);
            return;
        }
        prepareSource(registry, source.id);
    }

    private void prepareSource(SourceRegistry registry, String sourceId) {
        Job job = new Job(() -> prepareSource(registry, sourceId));
        start(job, UiLanguage.text(R.string.opds_checking_settings), UiLanguage.text(R.string.opds_settings_read_failed), task -> {
            try {
                SourceRegistry.Source source = registry.find(sourceId);
                if (source == null || !source.opds()) throw new IOException(UiLanguage.text(R.string.source_disconnected));
                URI endpoint = new URI(source.url);
                return new PreparedSource(endpoint, new OpdsClient.Credentials(
                        endpoint, source.username, registry.opdsPassword(sourceId)));
            } catch (IOException | IllegalArgumentException invalidSource) {
                throw new LoadError(UiErrors.describe(invalidSource.getMessage(),
                        UiLanguage.text(R.string.opds_settings_read_failed)));
            } catch (URISyntaxException invalidAddress) {
                throw new LoadError(UiLanguage.text(R.string.opds_address_invalid));
            }
        }, prepared -> {
            startUri = prepared.uri;
            credentials = prepared.credentials;
            updateButtons();
            openFeed(startUri, sourceName, false);
        }, null);
    }

    private static final class PreparedSource {
        final URI uri;
        final OpdsClient.Credentials credentials;

        PreparedSource(URI uri, OpdsClient.Credentials credentials) {
            this.uri = uri;
            this.credentials = credentials;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (pendingExport != null && pendingExport.file != null) {
            state.putString("export_file", pendingExport.file.getName());
            state.putString("export_name", pendingExport.name);
            state.putString("export_title", pendingExport.title);
            state.putString("export_mime", pendingExport.mime);
        }
    }

    @Override
    protected void onDestroy() {
        if (details != null) details.dismiss();
        stopJob();
        if (isFinishing() && pendingExport != null) remove(pendingExport.file);
        io.shutdown();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (working != null) {
            cancelJob();
        } else if (page != null && page.parent != null) {
            showExistingPage(page.parent);
        } else {
            super.onBackPressed();
        }
    }

    private void buildView() {
        LinearLayout root = column();
        root.setBackgroundColor(appearance.background);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, windowInsets) -> {
                Insets bounds = windowInsets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets keyboard = windowInsets.getInsets(WindowInsets.Type.ime());
                view.setPadding(bounds.left, bounds.top, bounds.right, Math.max(bounds.bottom, keyboard.bottom));
                return windowInsets;
            });
        }
        setContentView(root);

        LinearLayout header = row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(8), dp(16), dp(8));
        Button back = button("←", false);
        back.setTextSize(23);
        back.setContentDescription(UiLanguage.text(R.string.source_back));
        back.setOnClickListener(view -> onBackPressed());
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(52)));

        LinearLayout titles = column();
        title = text(sourceName, 26, appearance.ink, false);
        title.setTypeface(Appearance.serif());
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        titles.addView(title);
        sourceLine = text("", 13, appearance.muted, false);
        sourceLine.setSingleLine();
        sourceLine.setEllipsize(TextUtils.TruncateAt.END);
        sourceLine.setVisibility(View.GONE);
        titles.addView(sourceLine);
        header.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));

        reloadButton = button("⟳", false);
        reloadButton.setTextSize(24);
        reloadButton.setContentDescription(UiLanguage.text(R.string.opds_reload));
        reloadButton.setOnClickListener(view -> reload());
        header.addView(reloadButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        root.addView(header);

        searchButton = button(UiLanguage.text(R.string.opds_search_catalog), false);
        searchButton.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        searchButton.setPadding(dp(16), 0, dp(16), 0);
        searchButton.setTextColor(appearance.ink);
        searchButton.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.ripple),
                round(appearance.card, 18, appearance.surfaceOutline), round(0xffffffff, 18, 0)));
        searchButton.setOnClickListener(view -> search());
        append(root, searchButton, dp(48), 0);
        searchButton.setVisibility(View.GONE);

        statusStrip = column();
        statusStrip.setPadding(dp(14), dp(8), dp(14), dp(6));
        statusStrip.setBackground(round(appearance.soft, 15, 0));
        statusText = text("", 14, appearance.ink, false);
        statusStrip.addView(statusText);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(ColorStateList.valueOf(appearance.accent));
        statusStrip.addView(progress, new LinearLayout.LayoutParams(-1, dp(8)));
        statusAction = button("", false);
        statusStrip.addView(statusAction, new LinearLayout.LayoutParams(-2, dp(44)));
        append(root, statusStrip, -2, 8);
        statusStrip.setVisibility(View.GONE);

        list = new ListView(this);
        list.setDivider(null);
        list.setPadding(dp(20), dp(10), dp(20), dp(20));
        list.setClipToPadding(false);
        list.setSelector(new RippleDrawable(ColorStateList.valueOf(appearance.ripple),
                null, round(0xffffffff, 10, 0)));
        adapter = new FeedAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (working != null || pendingExport != null) return;
            FeedRow selected = adapter.getItem(position);
            if (selected.more) nextPage();
            else if (selected.entry != null) openEntry(selected.entry);
        });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        empty = text("", 16, appearance.muted, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(24), dp(8), dp(24), dp(24));
        root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        refresh(false);
    }

    private void reload() {
        if (working != null || pendingExport != null) return;
        if (startUri == null) {
            prepareSource(SourceRegistry.get(this), getIntent().getStringExtra(EXTRA_SOURCE_ID));
        } else {
            openFeed(page == null ? startUri : page.requested, page == null ? sourceName : page.label, false);
        }
    }

    private void openFeed(URI uri, String fallback, boolean push) {
        if (uri == null) return;
        if (push) {
            for (Page ancestor = page; ancestor != null; ancestor = ancestor.parent) {
                if (ancestor.requested.normalize().equals(uri.normalize())
                        || (ancestor.resolved != null && ancestor.resolved.normalize().equals(uri.normalize()))) {
                    showExistingPage(ancestor);
                    return;
                }
            }
        }
        Job job = new Job(() -> openFeed(uri, fallback, push));
        start(job, UiLanguage.text(R.string.opds_opening), UiLanguage.text(R.string.opds_open_failed),
                task -> OpdsClient.read(uri, credentials), feed -> accept(uri, fallback, push, feed), null);
    }

    private void accept(URI uri, String fallback, boolean push, OpdsClient.Feed feed) {
        Page previous = page;
        if (push) rememberScroll(previous);
        page = new Page(uri, nonBlank(feed.title, fallback), feed,
                push ? previous : previous == null ? null : previous.parent,
                !push && previous != null && previous.searchResults);
        refresh(false);
        hideStatus();
    }

    private void rememberScroll(Page owner) {
        if (owner == null) return;
        owner.first = list.getFirstVisiblePosition();
        View first = list.getChildAt(0);
        owner.top = first == null ? 0 : first.getTop() - list.getPaddingTop();
    }

    private void showExistingPage(Page existing) {
        if (page == existing) return;
        page = existing;
        refresh(true);
        hideStatus();
    }

    private void nextPage() {
        Page current = page;
        OpdsClient.Link next = current == null ? null : current.next();
        if (next == null) return;
        Job job = new Job(this::nextPage);
        start(job, UiLanguage.text(R.string.opds_loading_next), UiLanguage.text(R.string.opds_next_failed),
                task -> OpdsClient.read(next.uri, credentials), feed -> {
                    if (page != current) return;
                    rememberScroll(current);
                    current.append(feed, next.uri);
                    refresh(true);
                    hideStatus();
                }, null);
    }

    private OpdsClient.Feed searchFeed() {
        for (Page parent = page; parent != null; parent = parent.parent) {
            if (parent.search != null) return parent.search;
        }
        return null;
    }

    private void search() {
        OpdsClient.Feed feed = searchFeed();
        if (feed == null || working != null) return;
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextColor(appearance.ink);
        field.setHint(UiLanguage.text(R.string.opds_search_hint));
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        LinearLayout body = column();
        body.setPadding(dp(22), 0, dp(22), dp(8));
        body.addView(field, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(UiLanguage.text(R.string.opds_search_catalog))
                .setView(body)
                .setPositiveButton(UiLanguage.text(R.string.opds_find), null)
                .setNegativeButton(UiLanguage.text(R.string.opds_cancel), null).create();
        Runnable submit = () -> {
            String query = field.getText().toString().trim();
            if (query.isEmpty()) {
                field.setError(UiLanguage.text(R.string.opds_query_required));
                return;
            }
            dialog.dismiss();
            find(feed, query);
        };
        field.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            submit.run();
            return true;
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        field.requestFocus();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> submit.run());
    }

    private void find(OpdsClient.Feed feed, String query) {
        Job job = new Job(() -> find(feed, query));
        start(job, UiLanguage.text(R.string.opds_searching), UiLanguage.text(R.string.opds_search_failed), task -> {
            URI search = OpdsClient.searchUri(feed, query, credentials);
            if (search == null) throw new LoadError(UiLanguage.text(R.string.opds_search_unavailable));
            return new SearchResult(search, OpdsClient.read(search, credentials));
        }, this::acceptSearch, null);
    }

    private void acceptSearch(SearchResult result) {
        Page parent = page == null ? null : page.searchResults ? page.parent : page;
        if (parent == page) rememberScroll(parent);
        page = new Page(result.uri, nonBlank(result.feed.title, UiLanguage.text(R.string.opds_search)),
                result.feed, parent, true);
        refresh(false);
        hideStatus();
    }

    private void refresh(boolean restoreScroll) {
        title.setText(page == null ? sourceName : page.label);
        sourceLine.setText(sourceName);
        sourceLine.setVisibility(page != null && !sourceName.equals(page.label) ? View.VISIBLE : View.GONE);
        searchButton.setVisibility(searchFeed() != null ? View.VISIBLE : View.GONE);
        updateButtons();
        adapter.update(page);
        boolean hasRows = adapter.getCount() > 0;
        list.setVisibility(hasRows ? View.VISIBLE : View.GONE);
        empty.setVisibility(hasRows ? View.GONE : View.VISIBLE);
        empty.setText(page == null ? "" : UiLanguage.text(R.string.opds_empty_section));
        if (hasRows) {
            list.setSelectionFromTop(restoreScroll ? page.first : 0, restoreScroll ? page.top : 0);
        }
    }

    private void updateButtons() {
        boolean ready = working == null && pendingExport == null;
        searchButton.setEnabled(ready);
        reloadButton.setEnabled(ready);
    }

    private void openEntry(OpdsClient.Entry entry) {
        if (!entry.publication && entry.acquisitions.isEmpty() && entry.navigation != null) {
            openFeed(entry.navigation.uri, entry.title, true);
            return;
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        LinearLayout body = column();
        body.setPadding(dp(18), dp(18), dp(18), dp(14));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));

        LinearLayout hero = column();
        hero.setPadding(dp(17), dp(18), dp(17), dp(18));
        hero.setBackground(appearance.hero(dp(18), dp(1)));
        TextView bookTitle = text(nonBlank(entry.title, UiLanguage.text(R.string.opds_book)), 27, appearance.heroInk, false);
        bookTitle.setTypeface(Appearance.serif());
        if (Build.VERSION.SDK_INT >= 28) bookTitle.setAccessibilityHeading(true);
        hero.addView(bookTitle);
        if (!entry.author.isEmpty()) addTop(hero, text(entry.author, 15, appearance.heroMuted, true), 4);
        String format = formatSummary(entry);
        if (!format.isEmpty()) addTop(hero, text(format, 12, appearance.heroMuted, false), 8);
        body.addView(hero, new LinearLayout.LayoutParams(-1, -2));

        if (!entry.summary.isEmpty()) {
            TextView label = text(UiLanguage.text(R.string.opds_summary), 19, appearance.ink, false);
            label.setTypeface(Appearance.serif());
            if (Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
            addTop(body, label, 16);
            TextView summary = text(entry.summary, 15, appearance.ink, false);
            summary.setTextIsSelectable(true);
            summary.setLineSpacing(dp(3), 1f);
            addTop(body, summary, 5);
        }
        List<Acquisition> offers = acquisitions(entry);
        for (int index = 0; index < offers.size(); index++) {
            Acquisition offer = offers.get(index);
            Button download = button(offer.label, index == 0);
            download.setMinHeight(dp(48));
            download.setOnClickListener(view -> {
                if (details != null) details.dismiss();
                acquire(entry.title, offer);
            });
            addTop(body, download, index == 0 ? 14 : 6);
        }
        if (entry.navigation != null && entry.navigation.uri != null) {
            Button browse = button(UiLanguage.text(R.string.opds_open_section), false);
            browse.setOnClickListener(view -> {
                if (details != null) details.dismiss();
                openFeed(entry.navigation.uri, entry.title, true);
            });
            addTop(body, browse, 7);
        } else if (offers.isEmpty()) {
            addTop(body, text(UiLanguage.text(R.string.opds_no_downloads), 14, appearance.muted, false), 8);
        }

        details = new AlertDialog.Builder(this)
                .setView(scroll).setNegativeButton(UiLanguage.text(R.string.opds_close), null).create();
        details.show();
    }

    private static String formatSummary(OpdsClient.Entry entry) {
        Set<String> formats = new LinkedHashSet<>();
        boolean sampleOnly = true;
        for (OpdsClient.Link link : entry.acquisitions) {
            if (link.uri == null || link.format.isEmpty()) continue;
            formats.add(link.format.toUpperCase(Locale.ROOT));
            if (!link.hasRel("http://opds-spec.org/acquisition/sample")) sampleOnly = false;
        }
        if (formats.isEmpty()) return entry.audio ? UiLanguage.text(R.string.opds_audiobook) : "";
        String listed = TextUtils.join(" · ", formats);
        return sampleOnly ? UiLanguage.text(R.string.opds_format_sample, listed) : listed;
    }

    private List<Acquisition> acquisitions(OpdsClient.Entry entry) {
        ArrayList<Acquisition> result = new ArrayList<>();
        OpdsClient.Link convertible = null;
        Set<String> usedLabels = new HashSet<>();
        boolean nativeEpub = false;
        boolean nativeTxt = false;
        for (OpdsClient.Link link : entry.acquisitions) {
            if (link.uri == null || link.format.isEmpty()) continue;
            boolean sample = link.hasRel("http://opds-spec.org/acquisition/sample");
            String format = link.format;
            boolean fb2 = "fb2".equals(format) || "fb2.zip".equals(format);
            if (fb2 && !sample && (convertible == null || "fb2".equals(format))) convertible = link;
            nativeEpub |= "epub".equals(format) && !sample;
            nativeTxt |= "txt".equals(format) && !sample;
            String base = UiLanguage.text(sample ? R.string.opds_download_sample : R.string.opds_download, format.toUpperCase(Locale.ROOT));
            if (usedLabels.contains(base) && !link.title.isEmpty()) base += " · " + link.title;
            String label = base;
            for (int suffix = 2; !usedLabels.add(label); suffix++) label = base + " (" + suffix + ")";
            result.add(new Acquisition(link, format, mime(link, format), label, false, sample));
        }

        if (convertible != null && !nativeEpub) {
            result.add(0, new Acquisition(convertible, "epub", "application/epub+zip", UiLanguage.text(R.string.opds_download, "EPUB"), true, false));
        }
        if (convertible != null && !nativeTxt) {
            result.add(new Acquisition(convertible, "txt", "text/plain", UiLanguage.text(R.string.opds_download, "TXT"), true, false));
        }
        result.sort((left, right) -> Integer.compare(left.priority(), right.priority()));
        return result;
    }

    private void acquire(String title, Acquisition acquisition) {
        String name = fileName(title, acquisition.format);
        Job job = new Job(() -> acquire(title, acquisition));
        start(job, UiLanguage.text(R.string.opds_download_starting), UiLanguage.text(R.string.opds_download_failed),
                task -> saveAcquisition(acquisition, name, nonBlank(title, UiLanguage.text(R.string.opds_book)), task), this::exportComplete,
                export -> remove(export.file));
    }

    private Export saveAcquisition(Acquisition acquisition, String name, String title, Job task) throws IOException {
        if (!acquisition.convert && Build.VERSION.SDK_INT >= 29) {
            Uri saved = publishDownload(name, acquisition.mime,
                    output -> download(acquisition.link, output, task, Long.MAX_VALUE));
            recordShelf(saved, title, acquisition.mime);
            return new Export(null, saved, savedDisplayName(saved, name), title, acquisition.mime);
        }
        File prepared = File.createTempFile(TEMP_PREFIX, "." + acquisition.format, getCacheDir());
        boolean keep = false;
        try {
            if (acquisition.convert) {
                convert(acquisition, prepared, task);
            } else {
                try (OutputStream output = new FileOutputStream(prepared)) {
                    download(acquisition.link, output, task, Long.MAX_VALUE);
                }
            }
            checkInterrupted();
            if (Build.VERSION.SDK_INT >= 29) {
                task.report(UiLanguage.text(R.string.opds_saving));
                Uri saved = publishDownload(name, acquisition.mime, output -> {
                    try (InputStream input = new FileInputStream(prepared)) {
                        copy(input, output, Long.MAX_VALUE);
                    }
                });
                recordShelf(saved, title, acquisition.mime);
                return new Export(null, saved, savedDisplayName(saved, name), title, acquisition.mime);
            }
            keep = true;
            return new Export(prepared, null, name, title, acquisition.mime);
        } finally {
            if (!keep) remove(prepared);
        }
    }

    private void convert(Acquisition acquisition, File prepared, Job task) throws IOException {
        File original = File.createTempFile("opds-source-", "." + acquisition.link.format, getCacheDir());
        File fb2 = original;
        try {
            try (OutputStream output = new FileOutputStream(original)) {
                download(acquisition.link, output, task, 2L * MAX_CONVERSION_FB2);
            }
            checkInterrupted();
            if ("fb2.zip".equals(acquisition.link.format)) {
                fb2 = File.createTempFile("opds-unpack-", ".fb2", getCacheDir());
                unpackFb2(original, fb2);
            }
            task.report(UiLanguage.text(R.string.opds_converting, acquisition.format.toUpperCase(Locale.ROOT)));
            try (OutputStream output = new FileOutputStream(prepared)) {
                if ("epub".equals(acquisition.format)) Fb2Converter.toEpub(fb2, output);
                else Fb2Converter.toText(fb2, output);
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                throw new LoadError(UiLanguage.text(R.string.opds_fb2_conversion_failed));
            }
        } finally {
            if (!fb2.equals(original)) remove(fb2);
            remove(original);
        }
    }

    private static void unpackFb2(File archive, File destination) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            ZipEntry book = null;
            for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().toLowerCase(Locale.ROOT).endsWith(".fb2")) {
                    if (book != null) throw new LoadError(UiLanguage.text(R.string.opds_multiple_books_in_archive));
                    book = entry;
                }
            }
            if (book == null) throw new LoadError(UiLanguage.text(R.string.opds_fb2_missing));
            try (InputStream input = zip.getInputStream(book);
                 OutputStream output = new FileOutputStream(destination)) {
                copy(input, output, MAX_CONVERSION_FB2);
            }
        }
    }

    private void download(OpdsClient.Link link, OutputStream output, Job task, long limit) throws IOException {
        DownloadOutput progress = new DownloadOutput(output, task, limit);
        OpdsClient.download(link, credentials, progress);
        checkInterrupted();
        if (progress.size == 0) throw new LoadError(UiLanguage.text(R.string.opds_empty_download));
    }

    private Uri publishDownload(String name, String mime, Writer writer) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Книготор");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = getContentResolver().insert(collection, values);
        if (uri == null) throw new LoadError(UiLanguage.text(R.string.opds_downloads_creation_failed));
        boolean published = false;
        try {
            try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) throw new LoadError(UiLanguage.text(R.string.opds_opening_for_write_failed));
                writer.write(output);
            }
            checkInterrupted();
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (getContentResolver().update(uri, ready, null, null) != 1) {
                throw new LoadError(UiLanguage.text(R.string.opds_save_not_confirmed));
            }
            published = true;
            return uri;
        } finally {
            if (!published) {
                try {
                    getContentResolver().delete(uri, null, null);
                } catch (RuntimeException ignored) {
                    // Android still considers this entry pending.
                }
            }
        }
    }

    private void exportComplete(Export export) {
        if (export.uri != null) {
            status(UiLanguage.text(R.string.opds_saved, export.name), false, false, UiLanguage.text(R.string.opds_open), () -> openFile(export));
            return;
        }
        pendingExport = export;
        updateButtons();
        try {
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType(export.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    .putExtra(Intent.EXTRA_TITLE, export.name), SAVE_DOCUMENT);
            status(UiLanguage.text(R.string.opds_choose_save_folder), false, false, null, null);
        } catch (ActivityNotFoundException error) {
            pendingExport = null;
            remove(export.file);
            updateButtons();
            status(UiLanguage.text(R.string.opds_save_picker_unavailable), true, false, null, null);
        }
    }

    private void restoreExport(Bundle state) {
        if (state == null) return;
        String path = state.getString("export_file");
        String name = state.getString("export_name");
        String mime = state.getString("export_mime");
        String title = state.getString("export_title");
        if (path == null || name == null || mime == null || !path.startsWith(TEMP_PREFIX)
                || path.contains("/") || path.contains("\\")) return;
        File file = new File(getCacheDir(), path);
        if (file.isFile()) {
            pendingExport = new Export(file, null, name, nonBlank(title, name), mime);
            updateButtons();
            status(UiLanguage.text(R.string.opds_choose_save_folder), false, false, null, null);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != SAVE_DOCUMENT) return;
        Export export = pendingExport;
        pendingExport = null;
        updateButtons();
        if (export == null) return;
        if (result != RESULT_OK || data == null || data.getData() == null) {
            remove(export.file);
            hideStatus();
            if (page == null) reload();
            return;
        }
        Uri uri = data.getData();
        int granted = data.getFlags();
        Job job = new Job(null, () -> discardUnfinishedExport(export.file, uri));
        start(job, UiLanguage.text(R.string.opds_saving), UiLanguage.text(R.string.opds_save_failed), task -> {
            boolean saved = false;
            try {
                try (InputStream input = new FileInputStream(export.file);
                     OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                    if (output == null) throw new LoadError(UiLanguage.text(R.string.opds_opening_for_write_failed));
                    copy(input, output, Long.MAX_VALUE);
                }
                checkInterrupted();
                saved = true;
                if (persistReadGrant(uri, granted)) recordShelf(uri, export.title, export.mime);
                return new Export(null, uri, savedDisplayName(uri, export.name), export.title, export.mime);
            } finally {
                if (saved) remove(export.file);
                else discardUnfinishedExport(export.file, uri);
            }
        }, this::exportComplete, null);
    }

    private boolean persistReadGrant(Uri uri, int flags) {
        if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return false;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return true;
        } catch (SecurityException | IllegalArgumentException unsupported) {
            return false;
        }
    }

    private String savedDisplayName(Uri uri, String fallback) {
        // A document picker or MediaStore can rename a file (for example, to avoid a collision).
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) return nonBlank(cursor.getString(column), fallback);
            }
        } catch (RuntimeException ignored) {
            // A provider may allow writing but not expose metadata; the contents were saved anyway.
        }
        return fallback;
    }

    private void recordShelf(Uri uri, String title, String mime) {
        try {
            ShelfFiles.record(this, uri, title, mime);
        } catch (Exception ignored) {
            // The file was already saved independently of the shelf database.
        }
    }

    private void discardUnfinishedExport(File file, Uri uri) {
        remove(file);
        try {
            DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (Exception ignored) {
            // Some document providers cannot remove partial output.
        }
    }

    private void openFile(Export export) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(export.uri, export.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException | SecurityException error) {
            Toast.makeText(this, UiLanguage.text(R.string.opds_viewer_unavailable),
                    Toast.LENGTH_LONG).show();
        }
    }

    private <T> void start(Job job, String waiting, String failure, Io<T> run, Consumer<T> done,
                           Consumer<T> discarded) {
        if (working != null || isFinishing() || isDestroyed()) return;
        working = job;
        updateButtons();
        status(waiting, false, true, UiLanguage.text(R.string.opds_cancel), this::cancelJob);
        io.execute(() -> {
            if (!job.enter()) {
                if (job.beforeStartCancel != null) job.beforeStartCancel.run();
                return;
            }
            try {
                T result = run.execute(job);
                main.post(() -> {
                    if (working != job || isFinishing() || isDestroyed()) {
                        if (discarded != null) discarded.accept(result);
                        return;
                    }
                    working = null;
                    updateButtons();
                    done.accept(result);
                });
            } catch (IOException | RuntimeException failureCause) {
                String message = safeFailure(failureCause, failure);
                main.post(() -> {
                    if (working != job || isFinishing() || isDestroyed()) return;
                    working = null;
                    updateButtons();
                    status(message, true, false, job.retry == null ? null : UiLanguage.text(R.string.opds_retry), job.retry);
                });
            } finally {
                job.exit();
            }
        });
    }

    private static String safeFailure(Exception cause, String fallback) {
        if (cause instanceof LoadError) return cause.getMessage();
        if (cause instanceof InterruptedIOException && Thread.currentThread().isInterrupted()) {
            return UiLanguage.text(R.string.opds_canceled);
        }
        String message = cause.getMessage();
        if (message != null && HTTP_AUTH.matcher(message).find()) {
            return UiLanguage.text(R.string.opds_auth_failed);
        }
        return UiErrors.describeKnown(message, fallback);
    }

    private void cancelJob() {
        if (working == null) return;
        Runnable retry = working.retry;
        stopJob();
        updateButtons();
        status(UiLanguage.text(R.string.opds_canceled), false, false, retry == null ? null : UiLanguage.text(R.string.opds_retry), retry);
    }

    private void stopJob() {
        if (working == null) return;
        working.cancel();
        working = null;
    }

    private void status(String message, boolean error, boolean busy, String action, Runnable callback) {
        statusStrip.setVisibility(View.VISIBLE);
        statusText.setText(message);
        statusText.setTextColor(error ? appearance.error : appearance.ink);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        statusAction.setVisibility(action == null ? View.GONE : View.VISIBLE);
        statusAction.setText(action);
        statusAction.setOnClickListener(callback == null ? null : view -> callback.run());
    }

    private void hideStatus() {
        statusStrip.setVisibility(View.GONE);
        statusAction.setOnClickListener(null);
    }

    private static String mime(OpdsClient.Link link, String extension) {
        switch (extension) {
            case "epub": return "application/epub+zip";
            case "fb2": return "application/x-fictionbook+xml";
            case "fb2.zip": return "application/zip";
            case "txt": return "text/plain";
            case "pdf": return "application/pdf";
            case "mp3": return "audio/mpeg";
            case "m4a":
            case "m4b": return "audio/mp4";
            case "opus":
            case "ogg": return "audio/ogg";
            case "wav": return "audio/wav";
            case "flac": return "audio/flac";
            case "aac": return "audio/aac";
            default:
                String type = link.type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                return type.matches("[a-z0-9!#$&^_.+\\-]+/[a-z0-9!#$&^_.+\\-]+")
                        ? type : "application/octet-stream";
        }
    }

    private static String fileName(String title, String extension) {
        String base = nonBlank(title, "Книга").replaceAll("[\\x00-\\x1f\\\\/:*?\"<>|]", " ")
                .trim().replaceAll("^\\.+|[. ]+$", "");
        base = base.replaceFirst("(?i)\\." + Pattern.quote(extension) + "$", "");
        if (base.isEmpty()) base = "Книга";
        int length = base.codePointCount(0, base.length());
        if (length > 75) base = base.substring(0, base.offsetByCodePoints(0, 75));
        return base + "." + extension;
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static void remove(File file) {
        if (file != null) file.delete();
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    private static void copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) >= 0) {
            checkInterrupted();
            if (count > limit - total) throw new LoadError(UiLanguage.text(R.string.opds_fb2_conversion_size_limit));
            output.write(buffer, 0, count);
            total += count;
        }
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.HORIZONTAL);
        return view;
    }

    private void append(LinearLayout parent, View view, int height, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height);
        params.setMargins(dp(16), dp(marginTop), dp(16), 0);
        parent.addView(view, params);
    }

    private void addTop(LinearLayout parent, View view, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(marginTop);
        parent.addView(view, params);
    }

    private TextView text(String value, int size, int ink, boolean strong) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(ink);
        if (strong) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String label, boolean filled) {
        Button view = new Button(this);
        view.setText(label);
        view.setTextSize(14);
        view.setAllCaps(false);
        view.setTextColor(filled ? appearance.buttonInk : appearance.accent);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setStateListAnimator(null);
        view.setPadding(dp(10), 0, dp(10), 0);
        int ripple = filled ? appearance.buttonRipple : appearance.ripple;
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                round(filled ? appearance.accent : 0, 14, 0), round(0xffffffff, 14, 0)));
        return view;
    }

    private GradientDrawable round(int fill, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (border != 0) drawable.setStroke(dp(1), border);
        return drawable;
    }

    private final class Job {
        final Runnable retry;
        final Runnable beforeStartCancel;
        private Thread thread;
        private boolean cancelled;

        Job(Runnable retry) {
            this(retry, null);
        }

        Job(Runnable retry, Runnable beforeStartCancel) {
            this.retry = retry;
            this.beforeStartCancel = beforeStartCancel;
        }

        synchronized boolean enter() {
            if (cancelled) return false;
            thread = Thread.currentThread();
            return true;
        }

        synchronized void exit() {
            thread = null;
            Thread.interrupted();
        }

        synchronized void cancel() {
            cancelled = true;
            if (thread != null) thread.interrupt();
        }

        void report(String message) {
            main.post(() -> {
                if (working == this && !isFinishing() && !isDestroyed()) statusText.setText(message);
            });
        }
    }

    private interface Io<T> {
        T execute(Job task) throws IOException;
    }

    private interface Writer {
        void write(OutputStream output) throws IOException;
    }

    private static final class LoadError extends IOException {
        private static final long serialVersionUID = 1;

        LoadError(String message) {
            super(message);
        }
    }

    private static final class SearchResult {
        final URI uri;
        final OpdsClient.Feed feed;

        SearchResult(URI uri, OpdsClient.Feed feed) {
            this.uri = uri;
            this.feed = feed;
        }
    }

    private static final class Export {
        final File file;
        final Uri uri;
        final String name;
        final String title;
        final String mime;

        Export(File file, Uri uri, String name, String title, String mime) {
            this.file = file;
            this.uri = uri;
            this.name = name;
            this.title = title;
            this.mime = mime;
        }
    }

    private static final class Acquisition {
        final OpdsClient.Link link;
        final String format;
        final String mime;
        final String label;
        final boolean convert;
        final boolean sample;

        Acquisition(OpdsClient.Link link, String format, String mime, String label, boolean convert, boolean sample) {
            this.link = link;
            this.format = format;
            this.mime = mime;
            this.label = label;
            this.convert = convert;
            this.sample = sample;
        }

        int priority() {
            if (sample) return 2;
            return "epub".equals(format) ? 0 : 1;
        }
    }

    private static final class DownloadOutput extends FilterOutputStream {
        private final Job task;
        private final long limit;
        long size;
        private long tick;

        DownloadOutput(OutputStream output, Job task, long limit) {
            super(output);
            this.task = task;
            this.limit = limit;
        }

        @Override public void write(int value) throws IOException {
            progress(1);
            out.write(value);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            progress(length);
            out.write(bytes, offset, length);
        }

        private void progress(int length) throws IOException {
            checkInterrupted();
            if (length > limit - size) throw new LoadError(UiLanguage.text(R.string.opds_fb2_conversion_size_limit));
            size += length;
            long now = SystemClock.elapsedRealtime();
            if (now >= tick) {
                tick = now + 500;
                String received = size < 1024L * 1024L ? UiLanguage.text(R.string.opds_size_kib, size / 1024L)
                        : UiLanguage.text(R.string.opds_size_mib, size / 1048576.0);
                task.report(UiLanguage.text(R.string.opds_downloading, received));
            }
        }
    }

    private static final class Page {
        final Page parent;
        final boolean searchResults;
        final URI requested;
        final URI resolved;
        final String label;
        final List<OpdsClient.Entry> entries = new ArrayList<>();
        final Set<URI> visited = new HashSet<>();
        final Set<String> workIds = new HashSet<>();
        OpdsClient.Feed search;
        OpdsClient.Feed last;
        int first;
        int top;

        Page(URI requested, String label, OpdsClient.Feed feed, Page parent, boolean searchResults) {
            this.requested = requested;
            this.resolved = feed.uri;
            this.label = label;
            this.parent = parent;
            this.searchResults = searchResults;
            append(feed, requested);
        }

        void append(OpdsClient.Feed feed, URI url) {
            visited.add(url.normalize());
            if (feed.uri != null) visited.add(feed.uri.normalize());
            last = feed;
            if (feed.search != null && search == null) search = feed;
            for (OpdsClient.Entry entry : feed.entries) {
                if (entry.id.isEmpty() || workIds.add(entry.group + "\u0000" + entry.id)) entries.add(entry);
            }
        }

        OpdsClient.Link next() {
            OpdsClient.Link next = last.next;
            return next != null && next.uri != null && !visited.contains(next.uri.normalize()) ? next : null;
        }
    }

    private static final class FeedRow {
        final OpdsClient.Entry entry;
        final String group;
        final boolean more;

        FeedRow(OpdsClient.Entry entry, String group, boolean more) {
            this.entry = entry;
            this.group = group;
            this.more = more;
        }
    }

    private final class FeedAdapter extends BaseAdapter {
        final List<FeedRow> rows = new ArrayList<>();

        void update(Page page) {
            rows.clear();
            String previous = "";
            if (page != null) {
                for (OpdsClient.Entry entry : page.entries) {
                    if (!previous.equals(entry.group) && !entry.group.isEmpty()) {
                        rows.add(new FeedRow(null, entry.group, false));
                    }
                    previous = entry.group;
                    rows.add(new FeedRow(entry, null, false));
                }
                if (page.next() != null) rows.add(new FeedRow(null, null, true));
            }
            notifyDataSetChanged();
        }

        @Override public int getCount() { return rows.size(); }
        @Override public FeedRow getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return getItem(position).group == null; }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int position) {
            FeedRow row = getItem(position);
            return row.group != null ? 0 : row.more ? 1 : 2;
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            FeedRow item = getItem(position);
            if (item.group != null || item.more) {
                TextView value = recycled instanceof TextView ? (TextView) recycled
                        : text("", 15, appearance.muted, true);
                value.setText(item.more ? UiLanguage.text(R.string.opds_load_more) : item.group);
                value.setTextColor(item.more ? appearance.accent : appearance.ink);
                value.setTextSize(item.more ? 15 : 19);
                value.setTypeface(item.more ? Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        : Appearance.serif());
                if (Build.VERSION.SDK_INT >= 28) value.setAccessibilityHeading(!item.more);
                value.setPadding(dp(3), dp(item.more ? 7 : 13), dp(8), dp(5));
                value.setGravity(item.more ? Gravity.CENTER : Gravity.START | Gravity.CENTER_VERTICAL);
                value.setMinHeight(dp(item.more ? 48 : 36));
                return value;
            }
            LinearLayout layout;
            Cell cell;
            if (recycled instanceof LinearLayout) {
                layout = (LinearLayout) recycled;
                cell = (Cell) layout.getTag();
            } else {
                layout = column();
                LinearLayout content = row();
                content.setGravity(Gravity.CENTER_VERTICAL);
                content.setMinimumHeight(dp(61));
                content.setPadding(dp(3), dp(11), dp(5), dp(11));
                LinearLayout labels = column();
                TextView bookTitle = text("", 16, appearance.ink, true);
                bookTitle.setMaxLines(3);
                bookTitle.setEllipsize(TextUtils.TruncateAt.END);
                TextView secondary = text("", 12, appearance.muted, false);
                secondary.setMaxLines(2);
                secondary.setEllipsize(TextUtils.TruncateAt.END);
                labels.addView(bookTitle);
                labels.addView(secondary);
                content.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
                TextView mark = text("", 22, appearance.ink, false);
                mark.setPadding(dp(10), 0, 0, 0);
                content.addView(mark);
                layout.addView(content);
                View divider = new View(OpdsActivity.this);
                divider.setBackgroundColor(appearance.surfaceOutline);
                layout.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
                cell = new Cell(bookTitle, secondary, mark);
                layout.setTag(cell);
            }
            OpdsClient.Entry entry = item.entry;
            boolean navigation = !entry.publication && entry.acquisitions.isEmpty() && entry.navigation != null;
            cell.title.setText(nonBlank(entry.title, navigation ? UiLanguage.text(R.string.opds_section) : UiLanguage.text(R.string.opds_book)));
            String formats = navigation ? "" : formatSummary(entry);
            String caption = !entry.author.isEmpty() && !formats.isEmpty() ? entry.author + " · " + formats
                    : nonBlank(entry.author, nonBlank(formats, entry.summary));
            cell.secondary.setText(caption);
            cell.secondary.setVisibility(caption.isEmpty() ? View.GONE : View.VISIBLE);
            cell.mark.setText("›");
            cell.mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            return layout;
        }
    }

    private static final class Cell {
        final TextView title;
        final TextView secondary;
        final TextView mark;

        Cell(TextView title, TextView secondary, TextView mark) {
            this.title = title;
            this.secondary = secondary;
            this.mark = mark;
        }
    }
}
