package com.hnp.privatechatbot.service.tika;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects structural headings and clause boundaries in Persian and Latin organizational documents
 * (tender packages, contracts, policies, and IMS procedures / work instructions).
 *
 * <p>Implements Phase R1.2 of {@code RAG_IMPROVEMENT_PLAN.md}. Recognizes three hierarchy levels
 * so {@link SmartTextChunker} can keep full clauses intact and annotate every chunk with a
 * human-readable {@code section_path} breadcrumb (e.g., {@code "فصل ۳ › ماده ۵ › بند ۵-۲"}):
 * <ol>
 *   <li><b>Level 1 (Major Divisions):</b> {@code فصل}, {@code بخش}, {@code پیوست}, or Markdown {@code #}</li>
 *   <li><b>Level 2 (Articles &amp; Standard IMS Headings):</b> {@code ماده}, Markdown {@code ##}, or canonical
 *       IMS sections ({@code هدف}, {@code دامنه کاربرد}, {@code تعاریف}, {@code مسئولیت‌ها},
 *       {@code شرح روش اجرایی}, {@code سوابق}, {@code مراجع}, {@code پیوست‌ها})</li>
 *   <li><b>Level 3 (Sub-clauses, Notes &amp; Standalone Headings):</b> {@code بند}, {@code تبصره},
 *       hierarchical numeric outlines ({@code 3.2.1}, {@code ۳-۲)}, {@code ۵-۱-}), Markdown {@code ###},
 *       or short standalone heading lines followed by a blank line</li>
 * </ol>
 */
public final class StructureDetector {

    /** Detected structural boundary with its 1-based hierarchy depth (1..3) and clean display label. */
    public record Heading(int level, String label) {}

    private static final String DIGITS = "0-9۰-۹٠-٩";
    private static final String ORDINAL_WORDS =
            "اول|دوم|سوم|چهارم|پنجم|ششم|هفتم|هشتم|نهم|دهم|یازدهم|دوازدهم|یکم|[آابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی]";

    // Level 1: فصل / بخش / پیوست + number or ordinal word
    private static final Pattern LEVEL1_DIVISION = Pattern.compile(
            "^(فصل|بخش|پیوست)\\s+(?:[" + DIGITS + "]{1,4}|" + ORDINAL_WORDS + ")(?:\\s*[:：\\-–—.)]|\\s+|$)(.*)$"
    );

    // Level 2: ماده + number or ordinal word
    private static final Pattern LEVEL2_ARTICLE = Pattern.compile(
            "^(ماده)\\s+(?:[" + DIGITS + "]{1,4}|" + ORDINAL_WORDS + ")(?:\\s*[:：\\-–—.)]|\\s+|$)(.*)$"
    );

    // Level 2: Standard IMS procedure section headings (optionally preceded by a single section number like "۱-" or "4.")
    private static final Pattern LEVEL2_IMS_HEADING = Pattern.compile(
            "^(?:[" + DIGITS + "]{1,2}\\s*[.\\-–—)]\\s*)?"
            + "(هدف|اهداف|دامنه\\s*کاربرد|دامنه\\s*شمول|تعاریف(?:\\s*و\\s*اختصارات)?|اختصارات|"
            + "مسئولیت(?:[\u200C\\s]*ها|\\s*و\\s*اختیارات)?|شرح\\s*(?:روش\\s*اجرایی|عملیات|فرآیند|فرایند|اقدامات)|"
            + "سوابق(?:\\s*و\\s*فرم[\u200C\\s]*ها)?|مراجع|مدارک\\s*مرجع|مدارک\\s*مرتبط|پیوست[\u200C\\s]*ها)"
            + "\\s*[:：]?\\s*$"
    );

    // Level 3: بند / تبصره + number or compound clause code (e.g. بند ۳-۲-۱ or تبصره ۱)
    private static final Pattern LEVEL3_CLAUSE = Pattern.compile(
            "^(بند|تبصره)\\s*(?:[" + DIGITS + "]{1,3}(?:[.\\-/][" + DIGITS + "]{1,3})*)?(?:\\s*[:：\\-–—.)]|\\s+|$)(.*)$"
    );

    // Level 3: Multi-part numeric outline (e.g. "3.2.1 Scope", "۳-۲) مدارک", "۵-۱- شرایط")
    private static final Pattern LEVEL3_OUTLINE = Pattern.compile(
            "^([0-9۰-۹٠-٩]{1,2}(?:[.\\-][0-9۰-۹٠-٩]{1,3})+\\s*[.)\\-–—:：]?)\\s+(\\S.*)$"
    );

    // Markdown headings (#, ##, ###)
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^(#{1,4})\\s+(\\S.*)$");

    // Sentence-ending punctuation disqualifying a generic short line from being treated as a standalone heading
    private static final Pattern TERMINAL_PUNCTUATION = Pattern.compile(".*[.؟?!؛;،,]$");

    /**
     * Scoring tables and tables of contents also start with a decimal ("2.66 Chemicals 17", "3.2 Scope ..... 12").
     * A short trailing number or a dotted leader marks such a row. Treating it as a heading would label
     * every following page with that row.
     */
    private static final Pattern NUMBERED_ROW = Pattern.compile("^.*(?:\\s[" + DIGITS + "]{1,3}|\\.{4,}.*)$");

    private StructureDetector() {
    }

    /**
     * Evaluates a single trimmed line and returns a {@link Heading} if it opens a new structural section.
     *
     * @param line              trimmed current line (already normalized by {@link PersianTextNormalizer})
     * @param followedByBlank   true when the immediately following line in the source unit is blank
     * @param precededByBlank   true when the line is at the start of a unit or preceded by a blank line
     */
    public static Optional<Heading> detect(String line, boolean precededByBlank, boolean followedByBlank) {
        if (line == null) {
            return Optional.empty();
        }
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.length() > 140) {
            return Optional.empty();
        }

        // 1. Markdown headings
        Matcher md = MARKDOWN_HEADING.matcher(trimmed);
        if (md.matches()) {
            int hashes = md.group(1).length();
            int level = Math.min(3, hashes);
            return Optional.of(new Heading(level, compactLabel(md.group(2))));
        }

        // 2. IMS canonical headings (exact standalone line)
        Matcher ims = LEVEL2_IMS_HEADING.matcher(trimmed);
        if (ims.matches()) {
            return Optional.of(new Heading(2, compactLabel(trimmed.replaceAll("[:：]+$", "").strip())));
        }

        // 3. Level 1: فصل / بخش / پیوست
        Matcher div = LEVEL1_DIVISION.matcher(trimmed);
        if (div.matches() && isPlausibleHeadingLine(trimmed)) {
            return Optional.of(new Heading(1, compactLabel(trimmed)));
        }

        // 4. Level 2: ماده N
        Matcher art = LEVEL2_ARTICLE.matcher(trimmed);
        if (art.matches() && isPlausibleHeadingLine(trimmed)) {
            return Optional.of(new Heading(2, compactLabel(trimmed)));
        }

        // 5. Level 3: بند / تبصره
        Matcher clause = LEVEL3_CLAUSE.matcher(trimmed);
        if (clause.matches() && isPlausibleHeadingLine(trimmed)) {
            return Optional.of(new Heading(3, compactLabel(trimmed)));
        }

        // 6. Level 3: Multi-segment numeric outline (3.2.1 / ۳-۲))
        Matcher outline = LEVEL3_OUTLINE.matcher(trimmed);
        if (outline.matches() && trimmed.length() <= 110 && !NUMBERED_ROW.matcher(trimmed).matches()) {
            return Optional.of(new Heading(3, compactLabel(trimmed)));
        }

        // 7. Short standalone heading line (< 80 chars, surrounded by blank lines, no terminal sentence punctuation)
        if (precededByBlank && followedByBlank
                && trimmed.length() >= 4 && trimmed.length() < 80
                && containsLetter(trimmed)
                && !TERMINAL_PUNCTUATION.matcher(trimmed).matches()) {
            return Optional.of(new Heading(3, compactLabel(trimmed)));
        }

        return Optional.empty();
    }

    /** Formats active hierarchy levels into a {@code " › "}-delimited breadcrumb path. */
    public static String formatBreadcrumb(String[] levels) {
        StringBuilder sb = new StringBuilder();
        for (String level : levels) {
            if (level != null && !level.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(" › ");
                }
                sb.append(level);
            }
        }
        return sb.toString();
    }

    private static boolean isPlausibleHeadingLine(String line) {
        // Avoid matching inline mid-sentence references such as "ماده ۵ این قرارداد مقرر می‌دارد که..." when very long
        if (line.length() <= 75) {
            return true;
        }
        return !line.endsWith(".") && !line.endsWith("؛");
    }

    private static boolean containsLetter(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String compactLabel(String raw) {
        String cleaned = raw.replaceAll("\\s+", " ").replaceAll("[:：\\-–—]+$", "").strip();
        return cleaned.length() <= 65 ? cleaned : cleaned.substring(0, 65).strip() + "…";
    }
}
