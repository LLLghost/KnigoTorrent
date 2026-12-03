package ru.knigotor;

import static ru.knigotor.UiLanguage.text;

import ru.knigotor.core.Inpx;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

final class DownloadOptions {
    private static final long SMALL_TEXT_BYTES = 160_000;
    private static final long LARGE_TEXT_BYTES = 1_000_000;
    private static final long VERY_SMALL_TEXT_BYTES = 20_000;
    private static final long NORMAL_TEXT_BYTES = 64_000;
    private static final int MIN_SIZE_RATIO = 8;
    private static final Pattern LABEL_SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern FRAGMENT = Pattern.compile(
            "(?:^| )(?:фрагмент|отрывок|ознакомительная версия|неполная версия|неполное издание"
                    + "|неполный текст|сокращенная версия|сокращенный текст|превью"
                    + "|preview|sample|excerpt|abridged)(?: |$)");
    private static final Pattern FULL = Pattern.compile(
            "(?:^| )(?:полная версия|полный текст|полное издание|без сокращений"
                    + "|unabridged|complete edition|complete text|full version|full text)(?: |$)");
    private static final List<String> STANDARD_TEXT_FORMATS = Arrays.asList("epub", "fb2", "txt");

    private DownloadOptions() {
    }

    static final class Choice {
        final String label;
        final String extension;
        final List<CatalogSearch.Hit> candidates;
        final MainActivity.Format format;

        private Choice(String label, String extension, List<CatalogSearch.Hit> candidates,
                       MainActivity.Format format) {
            this.label = label;
            this.extension = extension;
            this.candidates = Collections.unmodifiableList(candidates);
            this.format = format;
        }

        MainActivity.Format operationFor(CatalogSearch.Hit candidate) {
            return nativeFormat(candidate.book.file).equals(extension)
                    ? MainActivity.Format.ORIGINAL : format;
        }
    }

    static List<Choice> choices(List<CatalogSearch.Hit> hits, boolean audio,
                                Predicate<CatalogSearch.Hit> routable) {
        List<Candidate> eligible = candidates(hits, audio, routable);
        if (eligible.isEmpty()) return Collections.emptyList();
        if (audio) {
            return Collections.singletonList(new Choice(text(R.string.book_audio_book), "", sorted(eligible, ""),
                    MainActivity.Format.ORIGINAL));
        }

        List<Choice> result = new ArrayList<>();
        for (String extension : STANDARD_TEXT_FORMATS) {
            addChoice(result, extension, eligible);
        }
        TreeSet<String> originals = new TreeSet<>();
        for (Candidate candidate : eligible) {
            if (!STANDARD_TEXT_FORMATS.contains(candidate.extension)) originals.add(candidate.extension);
        }
        for (String extension : originals) {
            addChoice(result, extension, eligible);
        }
        return Collections.unmodifiableList(result);
    }

    static CatalogSearch.Hit preferred(List<CatalogSearch.Hit> hits, boolean audio,
                                       Predicate<CatalogSearch.Hit> routable) {
        List<CatalogSearch.Hit> ordered = sorted(candidates(hits, audio, routable), "");
        return ordered.isEmpty() ? null : ordered.get(0);
    }

    private static void addChoice(List<Choice> destination, String extension, List<Candidate> eligible) {
        MainActivity.Format format = outputFormat(extension);
        List<Candidate> compatible = new ArrayList<>();
        for (Candidate candidate : eligible) {
            boolean nativeFormat = candidate.extension.equals(extension);
            boolean convert = (format == MainActivity.Format.EPUB || format == MainActivity.Format.TXT)
                    && BookMedia.convertible(candidate.hit.book);
            if (nativeFormat || convert) compatible.add(candidate);
        }
        if (!compatible.isEmpty()) {
            destination.add(new Choice(formatLabel(extension), extension, sorted(compatible, extension), format));
        }
    }

    private static MainActivity.Format outputFormat(String extension) {
        switch (extension) {
            case "epub": return MainActivity.Format.EPUB;
            case "fb2": return MainActivity.Format.FB2;
            case "txt": return MainActivity.Format.TXT;
            default: return MainActivity.Format.ORIGINAL;
        }
    }

    private static String formatLabel(String extension) {
        switch (extension) {
            case "": return text(R.string.book_original_file);
            case "djvu": return "DjVu";
            case "zip": return text(R.string.book_zip_archive);
            default: return extension.toUpperCase(Locale.ROOT);
        }
    }

    private static String nativeFormat(String path) {
        String extension = BookMedia.extension(path);
        switch (extension) {
            case "djv": return "djvu";
            case "htm": return "html";
            default: return extension;
        }
    }

    private static List<Candidate> candidates(List<CatalogSearch.Hit> hits, boolean audio,
                                              Predicate<CatalogSearch.Hit> routable) {
        List<Candidate> result = new ArrayList<>();
        Map<String, Long> largestComparable = new LinkedHashMap<>();
        for (CatalogSearch.Hit hit : hits) {
            if (BookMedia.audio(hit.book) != audio) continue;
            Candidate candidate = new Candidate(hit, routable == null || routable.test(hit));
            result.add(candidate);
            if (!audio && candidate.completeness != Completeness.FRAGMENT && sizeComparable(candidate.extension)) {
                largestComparable.merge(candidate.extension, hit.book.size, Math::max);
            }
        }
        for (Candidate candidate : result) {
            long size = candidate.hit.book.size;
            long other = largestComparable.getOrDefault(candidate.extension, 0L);
            boolean likelyFragment = (size <= SMALL_TEXT_BYTES && other >= LARGE_TEXT_BYTES)
                    || (size <= VERY_SMALL_TEXT_BYTES && other >= NORMAL_TEXT_BYTES);
            if (candidate.completeness == Completeness.UNMARKED && size > 0 && likelyFragment
                    && other >= size * MIN_SIZE_RATIO) {
                candidate.completeness = Completeness.SMALL_VARIANT;
            }
        }
        return result;
    }

    private static boolean sizeComparable(String extension) {
        switch (extension) {
            case "fb2":
            case "txt":
            case "epub":
            case "html":
                return true;
            default:
                return false;
        }
    }

    private static List<CatalogSearch.Hit> sorted(List<Candidate> eligible, String extension) {
        List<Candidate> ordered = new ArrayList<>(eligible);
        ordered.sort(Comparator.comparing((Candidate item) -> !item.routable)
                .thenComparing(item -> item.completeness)
                .thenComparing(item -> !extension.isEmpty() && !item.extension.equals(extension))
                .thenComparing(item -> !item.hit.book.archive.isEmpty())
                .thenComparing(item -> item.hit.sourceId)
                .thenComparing(item -> item.hit.sourceKey)
                .thenComparing(item -> item.hit.book.archive)
                .thenComparing(item -> item.hit.book.file));
        List<CatalogSearch.Hit> result = new ArrayList<>(ordered.size());
        for (Candidate item : ordered) result.add(item.hit);
        return result;
    }

    private enum Completeness {
        FULL, UNMARKED, SMALL_VARIANT, FRAGMENT
    }

    private static Completeness completeness(Inpx.Book book) {
        String title = normalizeLabel(book.title);
        String filename = normalizeLabel(book.file.substring(book.file.lastIndexOf('/') + 1));
        if (FRAGMENT.matcher(title).find() || FRAGMENT.matcher(filename).find()) {
            return Completeness.FRAGMENT;
        }
        if (FULL.matcher(title).find() || FULL.matcher(filename).find()) {
            return Completeness.FULL;
        }
        return Completeness.UNMARKED;
    }

    private static String normalizeLabel(String label) {
        return LABEL_SEPARATORS.matcher(label.toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll(" ").trim();
    }

    private static final class Candidate {
        final CatalogSearch.Hit hit;
        final String extension;
        final boolean routable;
        Completeness completeness;

        Candidate(CatalogSearch.Hit hit, boolean routable) {
            this.hit = hit;
            this.extension = nativeFormat(hit.book.file);
            this.routable = routable;
            this.completeness = completeness(hit.book);
        }
    }
}
