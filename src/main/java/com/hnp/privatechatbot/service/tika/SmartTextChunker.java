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
     * @param index       0-based sequential chunk index across the entire document
     * @param text        normalized chunk text to embed
     * @param unitNumber  1-based starting page/slide/sheet number, or 0 when unstructured
     * @param pageEnd     1-based ending page number when a section spans pages (equals {@code unitNumber} otherwise)
     * @param unitLabel   human-readable Persian location label (e.g., {@code "صفحه ۴"} or {@code "صفحه ۳ تا ۴"})
     * @param sectionPath hierarchical structural breadcrumb (e.g., {@code "فصل ۳ › ماده ۵ › بند ۵-۲"}), or empty
     */
    public record TextChunk(int index, String text, int unitNumber, int pageEnd, String unitLabel, String sectionPath) {
        public TextChunk(int index, String text, int unitNumber, String unitLabel) {
            this(index, text, unitNumber, unitNumber, unitLabel, "");
        }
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

    /**
     * Structure-aware section chunker (Phase R1.2 of {@code RAG_IMPROVEMENT_PLAN.md}).
     *
     * <p>Groups normalized lines across pages by structural boundaries detected via {@link StructureDetector}
     * (Persian/Latin clause numbering, IMS procedure headings, and standalone headings):
     * <ul>
     *   <li>Emits an entire clause/section as one intact chunk whenever its length is {@code <= maxSize}.</li>
     *   <li>Splits sections exceeding {@code maxSize} with {@link #splitSingleText} using {@code targetSize}
     *       and {@code overlap} while retaining their {@code sectionPath}.</li>
     *   <li>Merges tiny adjacent sections (e.g., a bare chapter heading or two-line preamble) up to
     *       {@code targetSize} so micro-chunks do not waste retrieval slots.</li>
     * </ul>
     */
    public static List<TextChunk> chunkSections(List<SourceUnit> units, int targetSize, int maxSize, int overlap) {
        if (units == null || units.isEmpty()) {
            return Collections.emptyList();
        }
        int safeTarget = Math.max(120, targetSize);
        int safeMax = Math.max(safeTarget, maxSize);
        int safeOverlap = Math.max(0, Math.min(overlap, safeTarget / 2));
        int tinyThreshold = Math.max(80, safeTarget / 5);

        List<SectionBlock> rawSections = detectSections(units);
        if (rawSections.isEmpty()) {
            return Collections.emptyList();
        }

        // Merge tiny introductory/heading-only blocks forward (or into predecessor at tail) up to safeTarget
        List<SectionBlock> mergedSections = new ArrayList<>();
        for (SectionBlock block : rawSections) {
            if (!mergedSections.isEmpty()) {
                SectionBlock prev = mergedSections.getLast();
                boolean prevIsTiny = prev.text.length() < tinyThreshold;
                boolean currentIsTinySameParent = block.text.length() < tinyThreshold
                        && sharesTopHeading(prev.sectionPath, block.sectionPath);
                if ((prevIsTiny || currentIsTinySameParent)
                        && (prev.text.length() + 2 + block.text.length()) <= safeTarget) {
                    String combinedText = prev.text + "\n\n" + block.text;
                    String combinedPath = !block.sectionPath.isBlank() && prev.text.length() < 90
                            ? block.sectionPath
                            : (!prev.sectionPath.isBlank() ? prev.sectionPath : block.sectionPath);
                    mergedSections.set(mergedSections.size() - 1, new SectionBlock(
                            combinedPath, combinedText, joinMarks(prev, block)));
                    continue;
                }
            }
            mergedSections.add(block);
        }

        List<TextChunk> out = new ArrayList<>();
        int globalIndex = 0;
        for (SectionBlock sec : mergedSections) {
            // Each slice cites the pages it covers. A long section must not hand its whole range to every slice.
            List<Slice> slices = sec.text.length() <= safeMax
                    ? List.of(new Slice(0, sec.text.length()))
                    : splitRanges(sec.text, safeTarget, safeOverlap);
            for (Slice slice : slices) {
                Location at = locate(sec.marks, slice);
                out.add(new TextChunk(
                        globalIndex++,
                        sec.text.substring(slice.start, slice.end),
                        at.pageStart,
                        at.pageEnd,
                        at.label,
                        sec.sectionPath
                ));
            }
        }
        return out;
    }

    /** Records that text from {@code offset} onward comes from the given page, slide or sheet. */
    private record PageMark(int offset, int page, String label) {}

    /** Half-open character range inside one section. */
    private record Slice(int start, int end) {}

    /** Page range and citation label of one slice. */
    private record Location(int pageStart, int pageEnd, String label) {}

    /** One structural section with the page boundaries that fall inside its text. */
    private record SectionBlock(String sectionPath, String text, List<PageMark> marks) {}

    /** Shifts the second block's page boundaries behind the first block and its blank separator line. */
    private static List<PageMark> joinMarks(SectionBlock first, SectionBlock second) {
        List<PageMark> joined = new ArrayList<>(first.marks);
        int shift = first.text.length() + 2;
        second.marks.forEach(m -> joined.add(new PageMark(m.offset + shift, m.page, m.label)));
        return joined;
    }

    /** Resolves the numbered units covered by a slice. Unnumbered text (page 0) never hides a real page. */
    private static Location locate(List<PageMark> marks, Slice slice) {
        PageMark first = null;
        PageMark last = null;
        String fallbackLabel = "";
        for (int i = 0; i < marks.size(); i++) {
            PageMark mark = marks.get(i);
            int markEnd = i + 1 < marks.size() ? marks.get(i + 1).offset : Integer.MAX_VALUE;
            if (mark.offset >= slice.end || markEnd <= slice.start) {
                continue;
            }
            if (fallbackLabel.isBlank()) {
                fallbackLabel = mark.label;
            }
            if (mark.page > 0) {
                first = first == null ? mark : first;
                last = mark;
            }
        }
        if (first == null) {
            return new Location(0, 0, fallbackLabel);
        }
        return new Location(first.page, last.page, formatSectionLocation(first.page, last.page, first.label));
    }

    private static List<SectionBlock> detectSections(List<SourceUnit> units) {
        List<SectionBlock> blocks = new ArrayList<>();
        String[] hierarchy = new String[3];
        StringBuilder currentBuf = new StringBuilder();
        String currentPath = "";
        List<PageMark> marks = new ArrayList<>();
        // In a paged file, text outside every page holds PDF bookmarks, not the headings of page 1.
        boolean paged = units.stream().anyMatch(u -> u != null && u.unitNumber() > 0);

        for (SourceUnit unit : units) {
            if (unit == null || unit.text() == null) {
                continue;
            }
            String normalized = PersianTextNormalizer.normalize(unit.text());
            if (normalized.isBlank()) {
                continue;
            }
            int unitPage = Math.max(0, unit.unitNumber());
            String unitLabel = unit.unitLabel() != null ? unit.unitLabel() : "";
            if (paged && unitPage == 0) {
                String extra = withoutPageText(normalized, units);
                if (!extra.isBlank()) {
                    blocks.add(new SectionBlock("", extra, List.of(new PageMark(0, 0, unitLabel))));
                }
                continue;
            }
            String[] lines = normalized.split("\\R", -1);

            for (int i = 0; i < lines.length; i++) {
                String rawLine = lines[i];
                String trimmed = rawLine.strip();
                if (trimmed.isEmpty()) {
                    if (!currentBuf.isEmpty() && !endsWithDoubleNewline(currentBuf)) {
                        currentBuf.append('\n');
                    }
                    continue;
                }

                boolean precededByBlank = (i == 0) || lines[i - 1].isBlank();
                boolean followedByBlank = (i + 1 < lines.length) && lines[i + 1].isBlank();

                var detected = StructureDetector.detect(trimmed, precededByBlank, followedByBlank);
                if (detected.isPresent()) {
                    String flushed = currentBuf.toString().strip();
                    if (!flushed.isEmpty()) {
                        blocks.add(new SectionBlock(currentPath, flushed, marks));
                    }
                    currentBuf.setLength(0);
                    marks = new ArrayList<>();
                    StructureDetector.Heading h = detected.get();
                    int idx = Math.max(0, Math.min(2, h.level() - 1));
                    hierarchy[idx] = h.label();
                    for (int clear = idx + 1; clear < hierarchy.length; clear++) {
                        hierarchy[clear] = null;
                    }
                    currentPath = StructureDetector.formatBreadcrumb(hierarchy);
                }

                if (!currentBuf.isEmpty() && currentBuf.charAt(currentBuf.length() - 1) != '\n') {
                    currentBuf.append('\n');
                }
                if (marks.isEmpty() || marks.getLast().page != unitPage) {
                    marks.add(new PageMark(currentBuf.length(), unitPage, unitLabel));
                }
                currentBuf.append(trimmed);
            }
        }

        String tail = currentBuf.toString().strip();
        if (!tail.isEmpty()) {
            blocks.add(new SectionBlock(currentPath, tail, marks));
        }
        return blocks;
    }

    /** Drops bookmark lines already printed on a page. Anything else, such as embedded text, is kept. */
    private static String withoutPageText(String outside, List<SourceUnit> units) {
        String pages = units.stream().filter(u -> u != null && u.unitNumber() > 0 && u.text() != null)
                .map(u -> PersianTextNormalizer.normalize(u.text()))
                .collect(java.util.stream.Collectors.joining("\n"));
        return outside.lines().map(String::strip).filter(line -> !line.isEmpty() && !pages.contains(line))
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private static boolean endsWithDoubleNewline(StringBuilder sb) {
        int len = sb.length();
        return len >= 2 && sb.charAt(len - 1) == '\n' && sb.charAt(len - 2) == '\n';
    }

    private static boolean sharesTopHeading(String pathA, String pathB) {
        if (pathA == null || pathB == null || pathA.isBlank() || pathB.isBlank()) {
            return true;
        }
        int idxA = pathA.indexOf(" › ");
        int idxB = pathB.indexOf(" › ");
        String topA = idxA > 0 ? pathA.substring(0, idxA) : pathA;
        String topB = idxB > 0 ? pathB.substring(0, idxB) : pathB;
        return topA.equals(topB);
    }

    private static String formatSectionLocation(int pageStart, int pageEnd, String startLabel) {
        if (pageStart > 0 && pageEnd > pageStart) {
            String unit = startLabel != null && startLabel.startsWith("اسلاید") ? "اسلاید " : "صفحه ";
            return unit + pageStart + " تا " + pageEnd;
        }
        if (startLabel != null && !startLabel.isBlank()) {
            return startLabel;
        }
        return pageStart > 0 ? "صفحه " + pageStart : "";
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

    /** Text of every range returned by {@link #splitRanges}. */
    private static List<String> splitSingleText(String text, int maxLen, int overlap) {
        return splitRanges(text, maxLen, overlap).stream()
                .map(slice -> text.substring(slice.start, slice.end))
                .toList();
    }

    /** Splits on natural boundaries and keeps offsets, so callers can map each slice back to its pages. */
    private static List<Slice> splitRanges(String text, int maxLen, int overlap) {
        if (text.length() <= maxLen) {
            return List.of(new Slice(0, text.length()));
        }

        List<Slice> slices = new ArrayList<>();
        int start = 0;
        int total = text.length();

        while (start < total) {
            int idealEnd = Math.min(start + maxLen, total);
            if (idealEnd == total) {
                addTrimmed(slices, text, start, total);
                break;
            }

            int splitAt = findBestBreakpoint(text, start, idealEnd);
            addTrimmed(slices, text, start, splitAt);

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
        return slices;
    }

    /** Drops surrounding whitespace from a range and skips it when nothing remains. */
    private static void addTrimmed(List<Slice> slices, String text, int start, int end) {
        while (start < end && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        if (start < end) {
            slices.add(new Slice(start, end));
        }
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
