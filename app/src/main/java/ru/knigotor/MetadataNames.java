package ru.knigotor;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MetadataNames {
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}\\p{M}]*\\.?");

    private MetadataNames() {
    }

    static boolean sameAuthors(List<String> expected, List<String> actual) {
        List<Name> left = names(expected);
        List<Name> right = names(actual);
        if (left.isEmpty() || left.size() != right.size()) return false;
        for (int index = left.size() - 1; index >= 0; index--) {
            Name author = left.get(index);
            for (int candidate = 0; candidate < right.size(); candidate++) {
                if (!author.key.equals(right.get(candidate).key)) continue;
                left.remove(index);
                right.remove(candidate);
                break;
            }
        }
        for (Name author : left) {
            int matched = -1;
            for (int candidate = 0; candidate < right.size(); candidate++) {
                if (!sameInitials(author, right.get(candidate))) continue;
                if (matched != -1) return false;
                matched = candidate;
            }
            if (matched == -1) return false;
            right.remove(matched);
        }
        return true;
    }

    private static boolean sameInitials(Name left, Name right) {
        if (left.words.size() < 3 || left.words.size() != right.words.size()) return false;
        List<Word> remaining = new ArrayList<>(right.words);
        List<Word> unmatched = new ArrayList<>();
        boolean sharedFullName = false;
        for (Word word : left.words) {
            int exact = exactWord(remaining, word.text);
            if (exact < 0) {
                unmatched.add(word);
            } else {
                Word paired = remaining.remove(exact);
                sharedFullName |= !word.initial && !paired.initial;
            }
        }
        if (!sharedFullName) return false;
        for (int index = 0; index < unmatched.size(); index++) {
            Word first = unmatched.get(index);
            Word second = remaining.get(index);
            if (!first.abbreviates(second) && !second.abbreviates(first)) return false;
        }
        return true;
    }

    private static int exactWord(List<Word> words, String text) {
        for (int index = 0; index < words.size(); index++) {
            if (text.equals(words.get(index).text)) return index;
        }
        return -1;
    }

    private static List<Name> names(List<String> labels) {
        List<Name> names = new ArrayList<>();
        for (String label : labels) {
            if (label == null) continue;
            Name name = new Name(label);
            if (!name.words.isEmpty()) names.add(name);
        }
        return names;
    }

    private static final class Name {
        final List<Word> words = new ArrayList<>();
        final String key;

        Name(String label) {
            String normalized = Normalizer.normalize(label, Normalizer.Form.NFKC)
                    .toLowerCase(Locale.ROOT).replace('ё', 'е');
            Matcher matcher = WORD.matcher(normalized);
            List<String> parts = new ArrayList<>();
            while (matcher.find()) {
                String token = matcher.group();
                boolean dotted = token.endsWith(".");
                Word word = new Word(dotted ? token.substring(0, token.length() - 1) : token, dotted);
                words.add(word);
                parts.add(word.text);
            }
            Collections.sort(parts);
            key = String.join(" ", parts);
        }
    }

    private static final class Word {
        final String text;
        final boolean initial;

        Word(String text, boolean dotted) {
            this.text = text;
            initial = (text.codePointCount(0, text.length()) == 1 && Character.isLetter(text.codePointAt(0)))
                    || (dotted && text.equals("дж"));
        }

        boolean abbreviates(Word name) {
            return initial && !name.initial && name.text.startsWith(text);
        }
    }
}
