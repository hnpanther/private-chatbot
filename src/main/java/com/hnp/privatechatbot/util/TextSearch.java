package com.hnp.privatechatbot.util;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Predicate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Text matching shared by the searchable admin lists.
 *
 * <p>Arabic and Persian letter variants, both Persian digit sets and the zero-width non-joiner are folded on
 * both sides, so a name typed with one keyboard is found with another. Every word of the search text must
 * appear in at least one searched column, in any order.
 */
public final class TextSearch {

    /** Longest accepted search text and the number of words used from it. */
    static final int MAX_LENGTH = 100;
    static final int MAX_WORDS = 8;

    /** Characters at the same position in both strings are equal for a search. */
    private static final String FROM = "\u064A\u0649\u0626\u0643\u0629\u0624\u0623\u0625\u0622\u200C\u00A0"
            + "\u06F0\u06F1\u06F2\u06F3\u06F4\u06F5\u06F6\u06F7\u06F8\u06F9"
            + "\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669";
    private static final String TO = "\u06CC\u06CC\u06CC\u06A9\u0647\u0648\u0627\u0627\u0627  "
            + "0123456789" + "0123456789";

    private TextSearch() {
    }

    /** The text as it is shown again in the search box: trimmed and limited in length. */
    public static String clean(String query) {
        String text = query == null ? "" : query.strip();
        return text.length() <= MAX_LENGTH ? text : text.substring(0, MAX_LENGTH).strip();
    }

    /** Applies the same folding as the database expression built by {@link #matches}. */
    static String fold(String text) {
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        StringBuilder folded = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            int at = FROM.indexOf(lower.charAt(i));
            folded.append(at < 0 ? lower.charAt(i) : TO.charAt(at));
        }
        return folded.toString();
    }

    /**
     * Text without spaces, half spaces and diacritics, and with folded letters and digits. Two names that only
     * differ in these are the same for a person.
     */
    public static String compact(String text) {
        return fold(java.text.Normalizer.normalize(text == null ? "" : text, java.text.Normalizer.Form.NFC))
                .replaceAll("[\\s\\p{M}\\p{Cf}]+", "");
    }

    private static List<String> words(String query) {
        return fold(clean(query)).lines().flatMap(line -> java.util.Arrays.stream(line.split("\\s+")))
                .filter(word -> !word.isEmpty()).distinct().limit(MAX_WORDS).toList();
    }

    /** In-memory variant for short lists that are loaded completely. */
    public static boolean matches(String query, String text) {
        String folded = fold(text);
        return words(query).stream().allMatch(folded::contains);
    }

    /** Folded form of a trusted SQL expression, for repositories without JPA. Compare it with {@link #patterns}. */
    public static String sql(String expression) {
        return "translate(lower(" + expression + "), '" + FROM + "', '" + TO + "')";
    }

    /** One {@code LIKE} pattern with the escape character {@code \} for each word. */
    public static List<String> patterns(String query) {
        // The wildcards of LIKE are ordinary characters in file names such as report_2024.pdf.
        return words(query).stream()
                .map(word -> "%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%").toList();
    }

    /** Database variant. A blank search text matches every row. */
    public static Predicate matches(CriteriaBuilder cb, String query, List<Expression<String>> columns) {
        List<Predicate> all = new ArrayList<>();
        for (String pattern : patterns(query)) {
            all.add(cb.or(columns.stream()
                    .map(column -> cb.like(cb.function("translate", String.class, cb.lower(column),
                            cb.literal(FROM), cb.literal(TO)), pattern, '\\'))
                    .toArray(Predicate[]::new)));
        }
        return cb.and(all.toArray(Predicate[]::new));
    }
}
