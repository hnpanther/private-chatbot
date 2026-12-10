package com.hnp.privatechatbot.service.tika;

import java.util.Set;

/**
 * Evaluates whether a PDF's digital text layer contains readable Persian/English prose,
 * visual-order reversed Persian lines, or corrupted font-encoding garbage requiring OCR fallback.
 *
 * <p>Adapted from {@code file-management}'s production PDF text quality analyzer:
 * <ul>
 *   <li>{@link Verdict#SOUND} — Genuine readable Persian or English prose.</li>
 *   <li>{@link Verdict#REVERSED} — Legacy Persian PDF export stored in visual LTR order;
 *       can be repaired directly in memory via {@link #repaired(String)} without running OCR.</li>
 *   <li>{@link Verdict#GARBAGE} — Corrupted ToUnicode font mapping (&ge; 50 words with &lt; 1%
 *       known function words); triggers automatic re-extraction through {@code tika-ocr}.</li>
 *   <li>{@link Verdict#SHORT} — Fewer than 50 words; accepted as-is unless completely blank.</li>
 * </ul>
 */
public final class TextQuality {

    /** Minimum word count required before declaring a text layer {@link Verdict#GARBAGE} or {@link Verdict#REVERSED}. */
    static final int MIN_WORDS = 50;

    /** High-frequency Persian and English function words that appear in virtually every prose paragraph. */
    private static final Set<String> FUNCTION_WORDS = Set.of(
            // Persian function words, prepositions, conjunctions, and common auxiliaries
            "از", "به", "در", "با", "بر", "تا", "که", "را", "این", "آن", "هم", "یا", "نه", "هر", "چه", "اگر",
            "است", "بود", "شد", "شود", "دارد", "داشت", "کند", "کرد", "باید", "شاید", "نیست", "هست",
            "برای", "همه", "دیگر", "چون", "پس", "ولی", "اما", "نیز", "بین", "روی", "زیر", "پیش", "نزد",
            "خود", "شما", "ایشان", "آنان", "همین", "همان", "چنین", "چنان", "کدام", "چند", "بسیار", "فقط",
            "بوده", "شده", "کرده", "می", "نمی", "ها", "های", "هایی", "ترین", "تر", "ام", "ای", "اند", "ایم",
            "واحد", "سازمان", "قرارداد", "ماده", "بند", "تبصره", "شرکت", "نامه", "گزارش", "پروژه",
            // English function words
            "the", "of", "to", "in", "for", "on", "at", "by", "with", "from", "as", "is", "are", "was", "were",
            "be", "been", "being", "have", "has", "had", "do", "does", "did", "will", "would", "can", "could",
            "should", "may", "might", "must", "shall", "not", "no", "or", "and", "but", "if", "than", "then",
            "so", "that", "this", "these", "those", "it", "its", "an", "all", "any", "each", "some", "more",
            "most", "other", "such", "only", "own", "same", "into", "over", "after", "before", "between",
            "under", "again", "there", "when", "where", "why", "how", "what", "which", "who", "whom"
    );

    public enum Verdict { SOUND, REVERSED, GARBAGE, SHORT }

    /** Quality evaluation result for a page or document text layer. */
    public record Score(Verdict verdict, int words, int normalHits, int reversedHits) {
    }

    private TextQuality() {
    }

    /** Scores the given text layer and returns its {@link Verdict}. */
    public static Score score(String text) {
        String folded = PersianTextNormalizer.foldForQualityCheck(text);
        int words = 0;
        int normalHits = 0;
        int reversedHits = 0;
        int i = 0;
        int len = folded.length();

        while (i < len) {
            int cp = folded.codePointAt(i);
            if (!Character.isLetter(cp)) {
                i += Character.charCount(cp);
                continue;
            }
            int start = i;
            while (i < len) {
                int c = folded.codePointAt(i);
                if (!Character.isLetter(c)) {
                    break;
                }
                i += Character.charCount(c);
            }
            String word = folded.substring(start, i);
            words++;
            boolean normal = FUNCTION_WORDS.contains(word);
            boolean reversed = FUNCTION_WORDS.contains(new StringBuilder(word).reverse().toString());
            if (normal) {
                normalHits++;
            }
            if (reversed && !normal) {
                reversedHits++;
            }
        }

        Verdict verdict;
        if (words < MIN_WORDS) {
            verdict = Verdict.SHORT;
        } else if (reversedHits > normalHits * 4 && reversedHits * 100 >= words) {
            verdict = Verdict.REVERSED;
        } else if ((normalHits + reversedHits) * 100 < words) {
            verdict = Verdict.GARBAGE;
        } else {
            verdict = Verdict.SOUND;
        }
        return new Score(verdict, words, normalHits, reversedHits);
    }

    /**
     * Repairs a visual-order {@link Verdict#REVERSED} Persian text layer line-by-line, reversing
     * RTL character order while keeping embedded digits and Latin words upright.
     */
    public static String repaired(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length());
        for (int l = 0; l < lines.length; l++) {
            if (l > 0) {
                out.append('\n');
            }
            String reversedLine = new StringBuilder(lines[l]).reverse().toString();
            int i = 0;
            int n = reversedLine.length();
            while (i < n) {
                int cp = reversedLine.codePointAt(i);
                if (staysUprightInReversedLine(cp)) {
                    int start = i;
                    i += Character.charCount(cp);
                    while (i < n) {
                        int next = reversedLine.codePointAt(i);
                        if (staysUprightInReversedLine(next)) {
                            i += Character.charCount(next);
                        } else if ((next == '.' || next == ',' || next == '/' || next == ':' || next == '-')
                                && i + 1 < n
                                && staysUprightInReversedLine(reversedLine.codePointAt(i + 1))) {
                            i += Character.charCount(next);
                        } else {
                            break;
                        }
                    }
                    out.append(new StringBuilder(reversedLine.substring(start, i)).reverse());
                } else {
                    out.appendCodePoint(cp);
                    i += Character.charCount(cp);
                }
            }
        }
        return out.toString();
    }

    private static boolean staysUprightInReversedLine(int cp) {
        if (Character.isDigit(cp)) {
            return true;
        }
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        return script == Character.UnicodeScript.LATIN;
    }
}
