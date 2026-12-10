package com.hnp.privatechatbot.service.tika;

import java.text.Normalizer;

/**
 * Normalizes extracted Persian and bilingual (Persian/English) text prior to quality scoring,
 * chunking, and vector embedding so queries match documents regardless of Arabic/Persian character variants.
 *
 * <p>Key transformations:
 * <ul>
 *   <li>Unifies Arabic Kaf ({@code ك}, {@code \u0643}) to Persian Kaf ({@code ک}, {@code \u06A9})</li>
 *   <li>Unifies Arabic Yeh ({@code ي}, {@code \u064A}, {@code ى}, {@code \u0649}) to Persian Yeh ({@code ی}, {@code \u06CC})</li>
 *   <li>Unifies Eastern Arabic digits ({@code ٠-٩}) to Persian digits ({@code ۰-۹}) or preserves ASCII digits</li>
 *   <li>Preserves zero-width non-joiner (ZWNJ {@code \u200C}) half-spaces while stripping invisible bidi/control noise</li>
 * </ul>
 */
public final class PersianTextNormalizer {

    private PersianTextNormalizer() {
    }

    /**
     * Applies canonical Unicode NFC composition, Arabic-to-Persian letter unification,
     * and clean whitespace normalization.
     */
    public static String normalize(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }

        String composed = Normalizer.normalize(input, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(composed.length());

        for (int i = 0; i < composed.length(); i++) {
            char c = composed.charAt(i);
            switch (c) {
                // Arabic Kaf variants -> Persian Kaf
                case '\u0643', '\u06AC', '\u06AD', '\u06AE' -> sb.append('\u06A9');
                // Arabic Yeh / Alef Maksura variants -> Persian Yeh
                case '\u064A', '\u0649', '\u0626' -> {
                    if (c == '\u0626') {
                        sb.append(c); // preserve Yeh with Hamza above (e.g., رئیس / آئین)
                    } else {
                        sb.append('\u06CC');
                    }
                }
                // Arabic Teh Marbuta -> Heh
                case '\u0629' -> sb.append('\u0647');
                // Arabic Waw with Hamza -> Waw
                case '\u0624' -> sb.append('\u0648');
                // Eastern Arabic-Indic digits (٠-٩) -> Persian digits (۰-۹)
                case '\u0660', '\u0661', '\u0662', '\u0663', '\u0664',
                     '\u0665', '\u0666', '\u0667', '\u0668', '\u0669' ->
                        sb.append((char) ('\u06F0' + (c - '\u0660')));
                // Tatweel (kashida) elongation character -> drop
                case '\u0640' -> {
                }
                // Non-breaking space -> regular space
                case '\u00A0', '\u2007', '\u202F' -> sb.append(' ');
                // Zero-width non-joiner (Persian half-space) -> preserve
                case '\u200C' -> sb.append('\u200C');
                // Strip other zero-width & bidi directional marks that pollute embeddings
                case '\u200B', '\u200D', '\u200E', '\u200F', '\uFEFF',
                     '\u202A', '\u202B', '\u202C', '\u202D', '\u202E' -> {
                }
                default -> {
                    if (c == '\r') {
                        sb.append('\n');
                    } else if (c == '\t' || !Character.isISOControl(c) || c == '\n') {
                        sb.append(c);
                    }
                }
            }
        }

        // Collapse horizontal whitespace runs and cap consecutive blank lines at 2
        String cleaned = sb.toString()
                .replaceAll("[ \\t]+", " ")
                .replaceAll(" *\n *", "\n")
                .replaceAll("\n{3,}", "\n\n")
                .strip();
        return cleaned;
    }

    /**
     * Folds a word to lowercase normalized form with Arabic diacritics (tashkil) stripped,
     * used exclusively for {@link TextQuality} lexical frequency checks.
     */
    public static String foldForQualityCheck(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String norm = normalize(text).toLowerCase(java.util.Locale.ROOT);
        // Strip Arabic harakat / diacritics (\u064B-\u065F, \u0670)
        return norm.replaceAll("[\\u064B-\\u065F\\u0670]", "");
    }
}
