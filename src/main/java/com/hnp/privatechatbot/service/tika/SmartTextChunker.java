package com.hnp.privatechatbot.service.tika;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Splits normalized document units into overlapping, sentence- and paragraph-aware text chunks
 * suitable for vector embedding and grounded RAG citation display.
 *
 * <p>Unlike naive fixed-offset character slicing, this chunker prefers splitting on:
 * <ol>
 *   <li>Markdown headings or double-newline paragraph boundaries ({@code \n\n})</li>
 *   <li>Single line breaks ({@code \n})</li>
 *   <li>Persian and Latin sentence terminators ({@code .}, {@code ؟}, {@code !}, {@code ؛}, {@code ;})</li>
 *   <li>Whitespace word boundaries</li>
 * </ol>
 */
public final class SmartTextChunker {

    /**
     * Single chunk produced from a document unit, carrying its structural citation metadata.
     *
     * @param index      0-based sequential chunk index across the entire document
     * @param text       normalized chunk text to embed
     * @param unitNumber 1-based page/slide/sheet number, or 0 when unstructured
     * @param unitLabel  human-readable Persian location label (e.g., {@code "صفحه ۴"})
     */
    public record TextChunk(int index, String text, int unitNumber, String unitLabel) {
    }

    /** Input text unit prior to chunking. */
    public record SourceUnit(int unitNumber, String unitLabel, String text) {
    }

    private SmartTextChunker() {
    }

    /**
     * Splits a list of extracted document units into overlapping chunks.
     *
     * @param units        extracted units (pages, slides, sheets, or whole text)
     * @param chunkSize    target maximum characters per chunk (e.g. 700)
     * @param chunkOverlap overlap characters carried from the tail of the previous chunk (e.g. 100)
     */
    public static List<TextChunk> chunkUnits(List<SourceUnit> units, int chunkSize, int chunkOverlap) {
        if (units == null || units.isEmpty()) {
            return Collections.emptyList();
        }
        int safeSize = Math.max(120, chunkSize);
        int safeOverlap = Math.max(0, Math.min(chunkOverlap, safeSize / 2));

        List<TextChunk> out = new ArrayList<>();
        int globalIndex = 0;

        for (SourceUnit unit : units) {
            if (unit == null || unit.text() == null) {
                continue;
            }
            String normalized = PersianTextNormalizer.normalize(unit.text());
            if (normalized.isBlank()) {
                continue;
            }

            List<String> slices = splitSingleText(normalized, safeSize, safeOverlap);
            for (String slice : slices) {
                if (!slice.isBlank()) {
                    out.add(new TextChunk(
                            globalIndex++,
                            slice,
                            Math.max(0, unit.unitNumber()),
                            unit.unitLabel() != null ? unit.unitLabel() : ""
                    ));
                }
            }
        }
        return out;
    }

    /** Keep each nonempty worksheet row independent, even when splitting oversized cells. */
    public static List<TextChunk> chunkSpreadsheetRows(List<SourceUnit> units, int chunkSize) {
        List<TextChunk> chunks = new ArrayList<>();
        for (SourceUnit unit : units) {
            int row = 0;
            for (String line : PersianTextNormalizer.normalize(unit.text()).lines().toList()) {
                if (line.isBlank()) continue;
                String label = unit.unitLabel() + " | ردیف متنی " + (++row);
                for (String part : splitSingleText(line, Math.max(120, chunkSize), 0)) {
                    chunks.add(new TextChunk(chunks.size(), part, unit.unitNumber(), label));
                }
            }
        }
        return chunks;
    }

    /** Convenience helper for chunking a single unstructured text string. */
    public static List<TextChunk> chunkText(String rawText, int chunkSize, int chunkOverlap) {
        if (rawText == null || rawText.isBlank()) {
            return Collections.emptyList();
        }
        return chunkUnits(List.of(new SourceUnit(0, "", rawText)), chunkSize, chunkOverlap);
    }

    private static List<String> splitSingleText(String text, int maxLen, int overlap) {
        if (text.length() <= maxLen) {
            return List.of(text);
        }

        List<String> chunks = new ArrayList<>();
        int start = 0;
        int total = text.length();

        while (start < total) {
            int idealEnd = Math.min(start + maxLen, total);
            if (idealEnd == total) {
                String tail = text.substring(start).strip();
                if (!tail.isEmpty()) {
                    chunks.add(tail);
                }
                break;
            }

            int splitAt = findBestBreakpoint(text, start, idealEnd);
            String piece = text.substring(start, splitAt).strip();
            if (!piece.isEmpty()) {
                chunks.add(piece);
            }

            int nextStart = Math.max(start + 1, splitAt - overlap);
            // Snap overlap start forward to a clean word boundary when possible
            if (overlap > 0 && nextStart > start + 1 && nextStart < splitAt) {
                int ws = findNextWhitespace(text, nextStart, splitAt);
                if (ws > nextStart && ws < splitAt) {
                    nextStart = ws + 1;
                }
            }
            start = nextStart;
        }
        return chunks;
    }

    private static int findBestBreakpoint(String text, int start, int maxEnd) {
        int minSearch = start + (maxEnd - start) / 2;

        // 1. Prefer paragraph break (\n\n)
        int para = text.lastIndexOf("\n\n", maxEnd);
        if (para >= minSearch) {
            return para + 2;
        }

        // 2. Prefer single line break (\n)
        int nl = text.lastIndexOf('\n', maxEnd);
        if (nl >= minSearch) {
            return nl + 1;
        }

        // 3. Prefer Persian or English sentence punctuation (. ؟ ! ؛ ;)
        for (int i = maxEnd - 1; i >= minSearch; i--) {
            char c = text.charAt(i);
            if (c == '.' || c == '؟' || c == '?' || c == '!' || c == '؛' || c == ';') {
                if (i + 1 >= text.length() || Character.isWhitespace(text.charAt(i + 1))) {
                    return i + 1;
                }
            }
        }

        // 4. Prefer word whitespace boundary
        for (int i = maxEnd; i >= minSearch; i--) {
            if (i < text.length() && Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }

        return maxEnd;
    }

    private static int findNextWhitespace(String text, int from, int limit) {
        for (int i = from; i < limit; i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
