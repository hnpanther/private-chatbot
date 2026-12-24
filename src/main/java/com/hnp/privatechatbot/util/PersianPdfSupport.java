package com.hnp.privatechatbot.util;

import com.ibm.icu.text.Bidi;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared offline Persian &amp; bidirectional PDF shaping, Markdown layout, table, and image renderer.
 *
 * <p>Used by both {@link com.hnp.privatechatbot.service.ReplyExportService} and
 * {@link com.hnp.privatechatbot.service.spreadsheet.AnalysisReportDocument} so both exports share
 * identical Persian letter joining (including {@code U+067E}, {@code U+0686}, {@code U+0698},
 * {@code U+06A9}, {@code U+06AF}, {@code U+06CC}), ZWNJ handling, font-safe sanitization,
 * per-paragraph direction detection, real bordered RTL tables with repeated headers, and
 * validated PNG embedding.
 */
public final class PersianPdfSupport {

    public static final String FONT_RESOURCE = "/static/fonts/vazirmatn/Vazirmatn-Regular.ttf";
    public static final int MAX_PDF_PAGES = 40;
    public static final float MARGIN = 44f;
    public static final float FOOTER_HEIGHT = 24f;
    public static final float BODY_FONT_SIZE = 10.5f;
    public static final float BODY_LEADING = 16f;
    public static final float TABLE_FONT_SIZE = 9.5f;
    public static final float TABLE_LEADING = 13.5f;
    public static final float CELL_PAD_X = 6f;
    public static final float CELL_PAD_Y = 4.5f;

    /** Maximum accepted PNG payload size (4 MB) and raster bounds for embedded chart/diagram visuals. */
    public static final int MAX_IMAGE_BYTES = 4 * 1024 * 1024;
    public static final int MAX_IMAGE_EDGE = 4096;
    public static final long MAX_IMAGE_PIXELS = 16_000_000L;

    private static final byte[] PNG_MAGIC = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+)$");
    private static final Pattern UNORDERED_LIST_PATTERN = Pattern.compile("^\\s*[-*+]\\s+(.+)$");
    private static final Pattern ORDERED_LIST_PATTERN = Pattern.compile("^\\s*([0-9\\u06F0-\\u06F9]+[.)])\\s+(.+)$");
    private static final Pattern INLINE_BOLD_PATTERN = Pattern.compile("\\*\\*([^*]+)\\*\\*|__([^_]+)__");
    private static final Pattern INLINE_CODE_PATTERN = Pattern.compile("`([^`]+)`");
    private static final Pattern INLINE_LINK_PATTERN = Pattern.compile("\\[([^\\]]+)]\\([^)]+\\)");

    /** Contextual shaping forms: {isolated, final, initial, medial}. 0 indicates form does not exist. */
    private static final Map<Character, char[]> SHAPES = buildShapes();

    private PersianPdfSupport() {
    }

    /** Loads the bundled Vazirmatn TrueType font into the PDF document. */
    public static PDFont loadFont(PDDocument document) throws IOException {
        try (InputStream in = PersianPdfSupport.class.getResourceAsStream(FONT_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Bundled Persian font is missing: " + FONT_RESOURCE);
            }
            return PDType0Font.load(document, in, true);
        }
    }

    /**
     * Shapes Arabic and Persian letters into Unicode Presentation Forms (including {@code U+FB56..U+FBFF})
     * so PDFBox renders connected Persian script accurately, handles ZWNJ as a join breaker, and strips
     * invisible format characters after shaping.
     */
    public static String shapePersianAndArabic(String logical) {
        if (logical == null || logical.isEmpty()) {
            return "";
        }
        String prepared = normalizeSymbols(logical);
        int len = prepared.length();
        StringBuilder out = new StringBuilder(len);

        for (int i = 0; i < len; i++) {
            char ch = prepared.charAt(i);
            if (isTransparent(ch)) {
                out.append(ch);
                continue;
            }
            if (isInvisibleControl(ch)) {
                // ZWNJ (U+200C) and similar marks break joining during lookaround, then are removed.
                continue;
            }

            // Handle Lam-Alef ligatures (U+0644 followed by Alef variants).
            if (ch == '\u0644') {
                int nextIdx = nextNonTransparent(prepared, i + 1);
                if (nextIdx >= 0) {
                    char nextCh = prepared.charAt(nextIdx);
                    char[] lig = lamAlefLigature(nextCh);
                    if (lig != null) {
                        boolean prevJoinsLeft = prevConnectsLeft(prepared, i - 1);
                        out.append(prevJoinsLeft ? lig[1] : lig[0]);
                        // Preserve any combining marks between Lam and Alef.
                        for (int t = i + 1; t < nextIdx; t++) {
                            if (isTransparent(prepared.charAt(t))) {
                                out.append(prepared.charAt(t));
                            }
                        }
                        i = nextIdx;
                        continue;
                    }
                }
            }

            char[] forms = SHAPES.get(ch);
            if (forms == null) {
                out.append(ch);
                continue;
            }

            boolean prevJoinsLeft = prevConnectsLeft(prepared, i - 1);
            boolean nextJoinsRight = canJoinLeft(forms) && nextConnectsRight(prepared, i + 1);

            char shaped;
            if (prevJoinsLeft && nextJoinsRight && forms[3] != 0) {
                shaped = forms[3]; // medial
            } else if (prevJoinsLeft && forms[1] != 0) {
                shaped = forms[1]; // final
            } else if (nextJoinsRight && forms[2] != 0) {
                shaped = forms[2]; // initial
            } else {
                shaped = forms[0]; // isolated
            }
            out.append(shaped);
        }
        return out.toString();
    }

    /**
     * Shapes Persian/Arabic text, strips invisible marks, applies Unicode BiDi reordering for the
     * target paragraph direction, and removes any code points unsupported by {@code font}.
     */
    public static String visualLine(String logical, boolean rtl, PDFont font) {
        if (logical == null || logical.isEmpty()) {
            return "";
        }
        String shaped = shapePersianAndArabic(logical);
        Bidi bidi = new Bidi(shaped, rtl ? Bidi.DIRECTION_RIGHT_TO_LEFT : Bidi.DIRECTION_LEFT_TO_RIGHT);
        String reordered = bidi.writeReordered(Bidi.DO_MIRRORING);
        return font == null ? reordered : sanitizeForFont(font, reordered);
    }

    /**
     * Detects paragraph direction from the first strong directional character.
     * Defaults to {@code defaultRtl} when no strong letter is present (e.g., pure numbers).
     */
    public static boolean isRtlParagraph(String text, boolean defaultRtl) {
        if (text == null || text.isBlank()) {
            return defaultRtl;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            byte dir = Character.getDirectionality(cp);
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true;
            }
            if (dir == Character.DIRECTIONALITY_LEFT_TO_RIGHT) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return defaultRtl;
    }

    /**
     * Validates and re-encodes an untrusted PNG image onto an opaque white background so PDFBox
     * embeds only clean, bounded raster bytes.
     *
     * @throws IllegalArgumentException if the bytes are not a valid PNG or exceed size/pixel bounds
     */
    public static byte[] sanitizePng(byte[] raw) {
        if (raw == null || raw.length < PNG_MAGIC.length || raw.length > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("Invalid or oversized PNG image");
        }
        for (int i = 0; i < PNG_MAGIC.length; i++) {
            if (raw[i] != PNG_MAGIC[i]) {
                throw new IllegalArgumentException("Image is not a valid PNG");
            }
        }
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(raw))) {
            if (iis == null) {
                throw new IllegalArgumentException("Cannot open PNG stream");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("No PNG reader available");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                if (!"png".equalsIgnoreCase(reader.getFormatName())) {
                    throw new IllegalArgumentException("Image format is not PNG");
                }
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > MAX_IMAGE_EDGE || h > MAX_IMAGE_EDGE
                        || (long) w * (long) h > MAX_IMAGE_PIXELS) {
                    throw new IllegalArgumentException("PNG dimensions exceed allowed bounds");
                }
                BufferedImage decoded = reader.read(0);
                if (decoded == null) {
                    throw new IllegalArgumentException("PNG could not be decoded");
                }
                BufferedImage opaque = new BufferedImage(decoded.getWidth(), decoded.getHeight(), BufferedImage.TYPE_INT_RGB);
                Graphics2D g = opaque.createGraphics();
                try {
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, opaque.getWidth(), opaque.getHeight());
                    g.drawImage(decoded, 0, 0, null);
                } finally {
                    g.dispose();
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ImageIO.write(opaque, "png", out);
                return out.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid PNG payload", ex);
        }
    }

    /** Replaces common typographic symbols/arrows with clean font-compatible equivalents. */
    static String normalizeSymbols(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            switch (cp) {
                case '\t', '\r', '\n', '\u00A0', '\u202F', '\u2009' -> sb.append(' ');
                case '\u2192', '\u2794', '\u27A1' -> sb.append("->");
                case '\u2190', '\u2B05' -> sb.append("<-");
                case '\u2194' -> sb.append("<->");
                case '\u2014', '\u2013', '\u2212' -> sb.append('-');
                case '\u2026' -> sb.append("...");
                case '\u2018', '\u2019' -> sb.append('\'');
                case '\u201C', '\u201D' -> sb.append('"');
                default -> {
                    if (cp >= 32 || cp == '\u200C') {
                        sb.appendCodePoint(cp);
                    }
                }
            }
        }
        return sb.toString();
    }

    /** Drops any code point that the embedded TrueType font cannot encode (such as emojis). */
    public static String sanitizeForFont(PDFont font, String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 32 || isInvisibleControl(cp)) {
                continue;
            }
            String ch = new String(Character.toChars(cp));
            if (canEncode(font, ch)) {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static boolean canEncode(PDFont font, String s) {
        try {
            font.encode(s);
            return true;
        } catch (IOException | IllegalArgumentException ex) {
            return false;
        }
    }

    /** Measures rendered text width in PDF points at the given font size. */
    public static float textWidth(PDFont font, String visualText, float fontSize) throws IOException {
        if (visualText == null || visualText.isEmpty()) {
            return 0f;
        }
        return font.getStringWidth(visualText) / 1000f * fontSize;
    }

    /**
     * Stateful A4 PDF layout helper supporting RTL/LTR paragraphs, Markdown headings/lists/code,
     * real bordered tables with automatic repeated headers across page breaks, and embedded PNGs.
     */
    public static final class PdfCanvas implements AutoCloseable {

        private static final Color INK_PRIMARY = new Color(28, 36, 40);
        private static final Color INK_HEADING = new Color(15, 76, 68);
        private static final Color INK_MUTED = new Color(96, 110, 114);
        private static final Color TABLE_HEADER_BG = new Color(232, 243, 241);
        private static final Color TABLE_ZEBRA_BG = new Color(248, 250, 250);
        private static final Color TABLE_BORDER = new Color(198, 212, 210);
        private static final Color CODE_BG = new Color(244, 246, 247);

        private final PDDocument document;
        private final PDFont font;
        private final int maxPages;
        private final boolean defaultRtl;
        private PDPageContentStream stream;
        private float cursorY;

        public PdfCanvas(PDDocument document, PDFont font, int maxPages, boolean defaultRtl) throws IOException {
            this.document = document;
            this.font = font;
            this.maxPages = maxPages;
            this.defaultRtl = defaultRtl;
            newPage();
        }

        public float contentWidth() {
            return PDRectangle.A4.getWidth() - (MARGIN * 2f);
        }

        private float minY() {
            return MARGIN + FOOTER_HEIGHT;
        }

        public void newPage() throws IOException {
            if (stream != null) {
                stream.close();
                stream = null;
            }
            if (document.getNumberOfPages() >= maxPages) {
                throw new IllegalArgumentException("این پاسخ برای یک فایل PDF طولانی‌تر از حد مجاز است");
            }
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            stream = new PDPageContentStream(document, page);
            cursorY = PDRectangle.A4.getHeight() - MARGIN;
        }

        public void ensureSpace(float neededHeight) throws IOException {
            if (cursorY - neededHeight < minY()) {
                newPage();
            }
        }

        public void addSpace(float points) {
            cursorY -= points;
        }

        /**
         * Renders Markdown prose with headings, unordered/ordered lists, bold emphasis, fenced code blocks,
         * and automatic per-paragraph RTL/LTR direction detection.
         */
        public void drawMarkdown(String markdown) throws IOException {
            if (markdown == null || markdown.isBlank()) {
                return;
            }
            String[] rawLines = markdown.replace("\r", "").split("\n", -1);
            boolean inCode = false;
            List<String> codeBuffer = new ArrayList<>();

            for (String rawLine : rawLines) {
                String stripped = rawLine.strip();
                if (stripped.startsWith("```")) {
                    if (inCode) {
                        drawCodeBlock(codeBuffer);
                        codeBuffer.clear();
                        inCode = false;
                    } else {
                        inCode = true;
                    }
                    continue;
                }
                if (inCode) {
                    codeBuffer.add(rawLine);
                    continue;
                }
                if (stripped.isEmpty()) {
                    addSpace(6f);
                    continue;
                }
                if (stripped.matches("^[-*_]{3,}$")) {
                    drawHorizontalRule();
                    continue;
                }

                Matcher heading = HEADING_PATTERN.matcher(stripped);
                if (heading.matches()) {
                    int level = heading.group(1).length();
                    String title = stripInlineMarkdown(heading.group(2));
                    float size = level == 1 ? 14.5f : level == 2 ? 12.8f : 11.5f;
                    addSpace(level == 1 ? 8f : 5f);
                    drawParagraph(title, size, size * 1.45f, true, INK_HEADING, 0f, isRtlParagraph(title, defaultRtl));
                    addSpace(3f);
                    continue;
                }

                Matcher unordered = UNORDERED_LIST_PATTERN.matcher(rawLine);
                if (unordered.matches()) {
                    String item = unordered.group(1);
                    boolean bold = isWholeLineBold(item);
                    String clean = stripInlineMarkdown(item);
                    boolean rtl = isRtlParagraph(clean, defaultRtl);
                    drawParagraph("- " + clean, BODY_FONT_SIZE, BODY_LEADING, bold, INK_PRIMARY, 14f, rtl);
                    continue;
                }

                Matcher ordered = ORDERED_LIST_PATTERN.matcher(rawLine);
                if (ordered.matches()) {
                    String marker = ordered.group(1);
                    String item = ordered.group(2);
                    boolean bold = isWholeLineBold(item);
                    String clean = stripInlineMarkdown(item);
                    boolean rtl = isRtlParagraph(clean, defaultRtl);
                    drawParagraph(marker + " " + clean, BODY_FONT_SIZE, BODY_LEADING, bold, INK_PRIMARY, 14f, rtl);
                    continue;
                }

                boolean bold = isWholeLineBold(stripped);
                String clean = stripInlineMarkdown(stripped);
                boolean rtl = isRtlParagraph(clean, defaultRtl);
                drawParagraph(clean, BODY_FONT_SIZE, BODY_LEADING, bold, INK_PRIMARY, 0f, rtl);
            }
            if (!codeBuffer.isEmpty()) {
                drawCodeBlock(codeBuffer);
            }
        }

        /** Draws a single styled heading line. */
        public void drawHeading(String text, float fontSize) throws IOException {
            addSpace(6f);
            drawParagraph(text, fontSize, fontSize * 1.45f, true, INK_HEADING, 0f, isRtlParagraph(text, defaultRtl));
            addSpace(2f);
        }

        /** Draws a muted note or caption line. */
        public void drawNote(String text) throws IOException {
            addSpace(3f);
            drawParagraph(text, 9.5f, 14f, false, INK_MUTED, 0f, isRtlParagraph(text, defaultRtl));
            addSpace(3f);
        }

        /** Wraps and draws a paragraph aligned according to {@code rtl}. */
        public void drawParagraph(String text, float fontSize, float leading, boolean bold,
                                  Color color, float indent, boolean rtl) throws IOException {
            if (text == null || text.isBlank()) {
                return;
            }
            float maxWidth = Math.max(60f, contentWidth() - indent);
            List<String> wrapped = wrapText(text, fontSize, maxWidth, rtl);
            for (String line : wrapped) {
                ensureSpace(leading);
                String visual = visualLine(line, rtl, font);
                float lineW = textWidth(font, visual, fontSize);
                float x = rtl
                        ? PDRectangle.A4.getWidth() - MARGIN - indent - lineW
                        : MARGIN + indent;
                writeText(visual, Math.max(MARGIN, x), cursorY, fontSize, bold, color);
                cursorY -= leading;
            }
        }

        /** Draws a left-aligned code block inside a light neutral container. */
        private void drawCodeBlock(List<String> lines) throws IOException {
            if (lines.isEmpty()) {
                return;
            }
            float fontSize = 9f;
            float leading = 13f;
            float pad = 8f;
            float maxWidth = contentWidth() - (pad * 2f);
            List<String> wrapped = new ArrayList<>();
            for (String raw : lines) {
                if (raw.isEmpty()) {
                    wrapped.add("");
                } else {
                    wrapped.addAll(wrapText(raw, fontSize, maxWidth, false));
                }
            }
            addSpace(4f);
            for (String line : wrapped) {
                ensureSpace(leading + 4f);
                stream.setNonStrokingColor(CODE_BG);
                stream.addRect(MARGIN, cursorY - leading + 3f, contentWidth(), leading);
                stream.fill();
                if (!line.isEmpty()) {
                    String visual = visualLine(line, false, font);
                    writeText(visual, MARGIN + pad, cursorY - 1f, fontSize, false, INK_PRIMARY);
                }
                cursorY -= leading;
            }
            addSpace(6f);
        }

        private void drawHorizontalRule() throws IOException {
            ensureSpace(12f);
            cursorY -= 4f;
            stream.setStrokingColor(TABLE_BORDER);
            stream.setLineWidth(0.75f);
            stream.moveTo(MARGIN, cursorY);
            stream.lineTo(PDRectangle.A4.getWidth() - MARGIN, cursorY);
            stream.stroke();
            cursorY -= 8f;
        }

        /**
         * Draws a real bordered table with wrapped cells, tinted header row, first column on the right
         * in RTL mode, and automatic header repetition across page breaks.
         */
        public void drawTable(String title, List<String> headers, List<List<String>> rows, boolean rtl)
                throws IOException {
            if (headers == null || headers.isEmpty()) {
                return;
            }
            addSpace(6f);
            if (title != null && !title.isBlank()) {
                drawHeading(title, 11.2f);
            }

            int cols = headers.size();
            float totalWidth = contentWidth();
            float[] colWidths = computeColumnWidths(headers, rows, totalWidth);
            List<List<String>> wrappedHeaders = wrapRowCells(headers, colWidths, rtl);
            float headerHeight = rowHeight(wrappedHeaders);

            ensureSpace(headerHeight + TABLE_LEADING + (CELL_PAD_Y * 2f));
            drawTableRow(wrappedHeaders, colWidths, headerHeight, rtl, true, false);

            int rowCount = rows == null ? 0 : rows.size();
            for (int r = 0; r < rowCount; r++) {
                List<String> padded = padRow(rows.get(r), cols);
                List<List<String>> wrappedCells = wrapRowCells(padded, colWidths, rtl);
                float height = rowHeight(wrappedCells);
                if (cursorY - height < minY()) {
                    newPage();
                    // Repeat the header row at the top of the new page.
                    drawTableRow(wrappedHeaders, colWidths, headerHeight, rtl, true, false);
                }
                drawTableRow(wrappedCells, colWidths, height, rtl, false, (r % 2) == 1);
            }
            addSpace(8f);
        }

        /** Embeds a validated PNG image scaled proportionally to fit the page width and remaining space. */
        public void drawImage(byte[] pngBytes, String caption) throws IOException {
            if (pngBytes == null || pngBytes.length == 0) {
                return;
            }
            PDImageXObject image = PDImageXObject.createFromByteArray(document, pngBytes, "visual.png");
            float maxW = contentWidth();
            float maxPageH = PDRectangle.A4.getHeight() - (MARGIN * 2f) - FOOTER_HEIGHT - 28f;
            float scale = Math.min(1f, Math.min(maxW / image.getWidth(), maxPageH / image.getHeight()));
            float drawW = image.getWidth() * scale;
            float drawH = image.getHeight() * scale;

            float captionH = (caption != null && !caption.isBlank()) ? 18f : 0f;
            ensureSpace(drawH + captionH + 14f);

            addSpace(4f);
            if (caption != null && !caption.isBlank()) {
                drawHeading(caption, 10.8f);
            }
            float x = MARGIN + (maxW - drawW) / 2f;
            float y = cursorY - drawH;
            stream.drawImage(image, x, y, drawW, drawH);
            stream.setStrokingColor(TABLE_BORDER);
            stream.setLineWidth(0.5f);
            stream.addRect(x, y, drawW, drawH);
            stream.stroke();
            cursorY = y - 10f;
        }

        /** Appends centered page numbers ({@code 1 / N}) to every page in the document. */
        public void finishAndStampPages() throws IOException {
            if (stream != null) {
                stream.close();
                stream = null;
            }
            int total = document.getNumberOfPages();
            for (int i = 0; i < total; i++) {
                String label = (i + 1) + " / " + total;
                String shown = visualLine(label, false, font);
                float labelW = textWidth(font, shown, 9f);
                try (PDPageContentStream footer = new PDPageContentStream(
                        document, document.getPage(i), PDPageContentStream.AppendMode.APPEND, true)) {
                    footer.beginText();
                    footer.setNonStrokingColor(INK_MUTED);
                    footer.setFont(font, 9f);
                    footer.newLineAtOffset((PDRectangle.A4.getWidth() - labelW) / 2f, 22f);
                    footer.showText(shown);
                    footer.endText();
                }
            }
        }

        @Override
        public void close() throws IOException {
            if (stream != null) {
                stream.close();
                stream = null;
            }
        }

        private void drawTableRow(List<List<String>> wrappedCells, float[] colWidths, float height,
                                  boolean rtl, boolean header, boolean zebra) throws IOException {
            float topY = cursorY;
            float bottomY = topY - height;
            float leftEdge = MARGIN;
            float totalW = contentWidth();

            if (header) {
                stream.setNonStrokingColor(TABLE_HEADER_BG);
                stream.addRect(leftEdge, bottomY, totalW, height);
                stream.fill();
            } else if (zebra) {
                stream.setNonStrokingColor(TABLE_ZEBRA_BG);
                stream.addRect(leftEdge, bottomY, totalW, height);
                stream.fill();
            }

            stream.setStrokingColor(TABLE_BORDER);
            stream.setLineWidth(0.5f);
            stream.addRect(leftEdge, bottomY, totalW, height);
            stream.stroke();

            float colX = rtl ? (MARGIN + totalW) : MARGIN;
            for (int c = 0; c < colWidths.length; c++) {
                float w = colWidths[c];
                float cellLeft = rtl ? (colX - w) : colX;
                float cellRight = rtl ? colX : (colX + w);

                if (c > 0) {
                    float dividerX = rtl ? cellRight : cellLeft;
                    stream.setStrokingColor(TABLE_BORDER);
                    stream.setLineWidth(0.5f);
                    stream.moveTo(dividerX, topY);
                    stream.lineTo(dividerX, bottomY);
                    stream.stroke();
                }

                List<String> lines = wrappedCells.get(c);
                float lineY = topY - CELL_PAD_Y - TABLE_FONT_SIZE;
                for (String line : lines) {
                    boolean cellRtl = isRtlParagraph(line, rtl);
                    String visual = visualLine(line, cellRtl, font);
                    float textW = textWidth(font, visual, TABLE_FONT_SIZE);
                    float textX = rtl
                            ? (cellRight - CELL_PAD_X - textW)
                            : (cellLeft + CELL_PAD_X);
                    textX = Math.max(cellLeft + 2f, Math.min(textX, cellRight - 2f));
                    writeText(visual, textX, lineY, TABLE_FONT_SIZE, header, header ? INK_HEADING : INK_PRIMARY);
                    lineY -= TABLE_LEADING;
                }
                colX = rtl ? cellLeft : cellRight;
            }
            cursorY = bottomY;
        }

        private float[] computeColumnWidths(List<String> headers, List<List<String>> rows, float totalWidth) {
            int cols = headers.size();
            float[] weights = new float[cols];
            Arrays.fill(weights, 1f);
            for (int c = 0; c < cols; c++) {
                int maxLen = Math.min(36, Math.max(4, headers.get(c).length()));
                if (rows != null) {
                    int sample = Math.min(25, rows.size());
                    for (int r = 0; r < sample; r++) {
                        List<String> row = rows.get(r);
                        if (c < row.size() && row.get(c) != null) {
                            maxLen = Math.max(maxLen, Math.min(36, row.get(c).length()));
                        }
                    }
                }
                weights[c] = maxLen;
            }
            float sum = 0f;
            for (float w : weights) sum += w;
            float minCol = Math.min(totalWidth / cols, 44f);
            float[] widths = new float[cols];
            float assigned = 0f;
            for (int c = 0; c < cols; c++) {
                widths[c] = Math.max(minCol, totalWidth * (weights[c] / sum));
                assigned += widths[c];
            }
            if (assigned > 0f && Math.abs(assigned - totalWidth) > 0.01f) {
                float factor = totalWidth / assigned;
                for (int c = 0; c < cols; c++) {
                    widths[c] *= factor;
                }
            }
            return widths;
        }

        private List<List<String>> wrapRowCells(List<String> cells, float[] colWidths, boolean rtl) throws IOException {
            List<List<String>> wrapped = new ArrayList<>(colWidths.length);
            for (int c = 0; c < colWidths.length; c++) {
                String val = c < cells.size() && cells.get(c) != null ? cells.get(c) : "";
                float innerW = Math.max(18f, colWidths[c] - (CELL_PAD_X * 2f));
                boolean cellRtl = isRtlParagraph(val, rtl);
                List<String> lines = val.isBlank() ? List.of("") : wrapText(val, TABLE_FONT_SIZE, innerW, cellRtl);
                wrapped.add(lines);
            }
            return wrapped;
        }

        private float rowHeight(List<List<String>> wrappedCells) {
            int maxLines = 1;
            for (List<String> cellLines : wrappedCells) {
                maxLines = Math.max(maxLines, cellLines.size());
            }
            return (maxLines * TABLE_LEADING) + (CELL_PAD_Y * 2f);
        }

        private static List<String> padRow(List<String> row, int cols) {
            List<String> padded = new ArrayList<>(cols);
            for (int c = 0; c < cols; c++) {
                padded.add(row != null && c < row.size() && row.get(c) != null ? row.get(c) : "");
            }
            return padded;
        }

        private List<String> wrapText(String paragraph, float fontSize, float maxWidth, boolean rtl) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (String word : paragraph.split(" ")) {
                String candidate = current.isEmpty() ? word : current + " " + word;
                if (textWidth(font, visualLine(candidate, rtl, font), fontSize) <= maxWidth) {
                    current.setLength(0);
                    current.append(candidate);
                    continue;
                }
                if (!current.isEmpty()) {
                    lines.add(current.toString());
                    current.setLength(0);
                }
                if (textWidth(font, visualLine(word, rtl, font), fontSize) <= maxWidth) {
                    current.append(word);
                } else {
                    lines.addAll(splitLongWord(word, fontSize, maxWidth, rtl));
                }
            }
            if (!current.isEmpty()) {
                lines.add(current.toString());
            }
            return lines.isEmpty() ? List.of("") : lines;
        }

        private List<String> splitLongWord(String word, float fontSize, float maxWidth, boolean rtl) throws IOException {
            List<String> parts = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (int i = 0; i < word.length(); ) {
                int cp = word.codePointAt(i);
                String next = current + new String(Character.toChars(cp));
                if (textWidth(font, visualLine(next, rtl, font), fontSize) > maxWidth && !current.isEmpty()) {
                    parts.add(current.toString());
                    current.setLength(0);
                } else {
                    current.appendCodePoint(cp);
                    i += Character.charCount(cp);
                }
            }
            if (!current.isEmpty()) {
                parts.add(current.toString());
            }
            return parts;
        }

        private void writeText(String visualText, float x, float y, float fontSize, boolean bold, Color color)
                throws IOException {
            if (visualText == null || visualText.isEmpty()) {
                return;
            }
            stream.beginText();
            stream.setNonStrokingColor(color);
            if (bold) {
                stream.setStrokingColor(color);
                stream.setLineWidth(0.32f);
                stream.setRenderingMode(RenderingMode.FILL_STROKE);
            } else {
                stream.setRenderingMode(RenderingMode.FILL);
            }
            stream.setFont(font, fontSize);
            stream.newLineAtOffset(x, y);
            stream.showText(visualText);
            stream.endText();
            if (bold) {
                stream.setRenderingMode(RenderingMode.FILL);
            }
        }

        private static boolean isWholeLineBold(String text) {
            String trimmed = text.strip();
            return (trimmed.startsWith("**") && trimmed.endsWith("**") && trimmed.length() > 4)
                    || (trimmed.startsWith("__") && trimmed.endsWith("__") && trimmed.length() > 4);
        }

        private static String stripInlineMarkdown(String text) {
            String result = INLINE_LINK_PATTERN.matcher(text).replaceAll("$1");
            result = INLINE_BOLD_PATTERN.matcher(result).replaceAll(m -> m.group(1) != null ? m.group(1) : m.group(2));
            result = INLINE_CODE_PATTERN.matcher(result).replaceAll("$1");
            return result.replaceAll("(?<!\\*)\\*([^*]+)\\*(?!\\*)", "$1").strip();
        }
    }

    // ── Contextual Arabic & Persian Shaping Tables ───────────────────────────

    private static boolean canJoinLeft(char[] forms) {
        return forms != null && forms[2] != 0;
    }

    private static boolean canJoinRight(char[] forms) {
        return forms != null && forms[1] != 0;
    }

    private static boolean prevConnectsLeft(String s, int idx) {
        for (int i = idx; i >= 0; i--) {
            char ch = s.charAt(i);
            if (isTransparent(ch)) continue;
            if (ch == '\u200D') return true; // ZWJ forces join
            if (ch == '\u200C') return false; // ZWNJ breaks join
            return canJoinLeft(SHAPES.get(ch));
        }
        return false;
    }

    private static boolean nextConnectsRight(String s, int idx) {
        for (int i = idx; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (isTransparent(ch)) continue;
            if (ch == '\u200D') return true; // ZWJ forces join
            if (ch == '\u200C') return false; // ZWNJ breaks join
            return canJoinRight(SHAPES.get(ch));
        }
        return false;
    }

    private static int nextNonTransparent(String s, int idx) {
        for (int i = idx; i < s.length(); i++) {
            if (!isTransparent(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isTransparent(char ch) {
        return (ch >= '\u064B' && ch <= '\u065F') || ch == '\u0670' || (ch >= '\u06D6' && ch <= '\u06ED');
    }

    private static boolean isInvisibleControl(int cp) {
        return cp == '\u200B' || cp == '\u200C' || cp == '\u200D'
                || cp == '\u200E' || cp == '\u200F'
                || (cp >= '\u202A' && cp <= '\u202E')
                || (cp >= '\u2066' && cp <= '\u2069')
                || cp == '\uFEFF' || cp == '\u00AD';
    }

    private static char[] lamAlefLigature(char alef) {
        return switch (alef) {
            case '\u0622' -> new char[]{'\uFEF5', '\uFEF6'}; // Lam + Alef Madda
            case '\u0623' -> new char[]{'\uFEF7', '\uFEF8'}; // Lam + Alef Hamza Above
            case '\u0625' -> new char[]{'\uFEF9', '\uFEFA'}; // Lam + Alef Hamza Below
            case '\u0627' -> new char[]{'\uFEFB', '\uFEFC'}; // Lam + Alef
            default -> null;
        };
    }

    private static Map<Character, char[]> buildShapes() {
        Map<Character, char[]> m = new HashMap<>(64);
        // Right-joining only (isolated, final, 0, 0)
        m.put('\u0621', new char[]{'\uFE80', 0, 0, 0}); // Hamza (non-joining)
        m.put('\u0622', new char[]{'\uFE81', '\uFE82', 0, 0}); // Alef Madda
        m.put('\u0623', new char[]{'\uFE83', '\uFE84', 0, 0}); // Alef Hamza Above
        m.put('\u0624', new char[]{'\uFE85', '\uFE86', 0, 0}); // Waw Hamza
        m.put('\u0625', new char[]{'\uFE87', '\uFE88', 0, 0}); // Alef Hamza Below
        m.put('\u0627', new char[]{'\uFE8D', '\uFE8E', 0, 0}); // Alef
        m.put('\u0629', new char[]{'\uFE93', '\uFE94', 0, 0}); // Teh Marbuta
        m.put('\u062F', new char[]{'\uFEA9', '\uFEAA', 0, 0}); // Dal
        m.put('\u0630', new char[]{'\uFEAB', '\uFEAC', 0, 0}); // Thal
        m.put('\u0631', new char[]{'\uFEAD', '\uFEAE', 0, 0}); // Reh
        m.put('\u0632', new char[]{'\uFEAF', '\uFEB0', 0, 0}); // Zain
        m.put('\u0698', new char[]{'\uFB8A', '\uFB8B', 0, 0}); // Persian Jeh
        m.put('\u0648', new char[]{'\uFEED', '\uFEEE', 0, 0}); // Waw
        m.put('\u0649', new char[]{'\uFEEF', '\uFEF0', 0, 0}); // Alef Maksura
        m.put('\u06C0', new char[]{'\uFBA4', '\uFBA5', 0, 0}); // Heh with Yeh Above

        // Dual-joining Arabic & Persian letters (isolated, final, initial, medial)
        m.put('\u0626', new char[]{'\uFE89', '\uFE8A', '\uFE8B', '\uFE8C'}); // Yeh Hamza
        m.put('\u0628', new char[]{'\uFE8F', '\uFE90', '\uFE91', '\uFE92'}); // Beh
        m.put('\u067E', new char[]{'\uFB56', '\uFB57', '\uFB58', '\uFB59'}); // Persian Peh
        m.put('\u062A', new char[]{'\uFE95', '\uFE96', '\uFE97', '\uFE98'}); // Teh
        m.put('\u062B', new char[]{'\uFE99', '\uFE9A', '\uFE9B', '\uFE9C'}); // Theh
        m.put('\u062C', new char[]{'\uFE9D', '\uFE9E', '\uFE9F', '\uFEA0'}); // Jeem
        m.put('\u0686', new char[]{'\uFB7A', '\uFB7B', '\uFB7C', '\uFB7D'}); // Persian Tcheh
        m.put('\u062D', new char[]{'\uFEA1', '\uFEA2', '\uFEA3', '\uFEA4'}); // Hah
        m.put('\u062E', new char[]{'\uFEA5', '\uFEA6', '\uFEA7', '\uFEA8'}); // Khah
        m.put('\u0633', new char[]{'\uFEB1', '\uFEB2', '\uFEB3', '\uFEB4'}); // Seen
        m.put('\u0634', new char[]{'\uFEB5', '\uFEB6', '\uFEB7', '\uFEB8'}); // Sheen
        m.put('\u0635', new char[]{'\uFEB9', '\uFEBA', '\uFEBB', '\uFEBC'}); // Sad
        m.put('\u0636', new char[]{'\uFEBD', '\uFEBE', '\uFEBF', '\uFEC0'}); // Dad
        m.put('\u0637', new char[]{'\uFEC1', '\uFEC2', '\uFEC3', '\uFEC4'}); // Tah
        m.put('\u0638', new char[]{'\uFEC5', '\uFEC6', '\uFEC7', '\uFEC8'}); // Zah
        m.put('\u0639', new char[]{'\uFEC9', '\uFECA', '\uFECB', '\uFECC'}); // Ain
        m.put('\u063A', new char[]{'\uFECD', '\uFECE', '\uFECF', '\uFED0'}); // Ghain
        m.put('\u0640', new char[]{'\u0640', '\u0640', '\u0640', '\u0640'}); // Tatweel
        m.put('\u0641', new char[]{'\uFED1', '\uFED2', '\uFED3', '\uFED4'}); // Feh
        m.put('\u0642', new char[]{'\uFED5', '\uFED6', '\uFED7', '\uFED8'}); // Qaf
        m.put('\u0643', new char[]{'\uFED9', '\uFEDA', '\uFEDB', '\uFEDC'}); // Arabic Kaf
        m.put('\u06A9', new char[]{'\uFB8E', '\uFB8F', '\uFB90', '\uFB91'}); // Persian Keheh
        m.put('\u06AF', new char[]{'\uFB92', '\uFB93', '\uFB94', '\uFB95'}); // Persian Gaf
        m.put('\u0644', new char[]{'\uFEDD', '\uFEDE', '\uFEDF', '\uFEE0'}); // Lam
        m.put('\u0645', new char[]{'\uFEE1', '\uFEE2', '\uFEE3', '\uFEE4'}); // Meem
        m.put('\u0646', new char[]{'\uFEE5', '\uFEE6', '\uFEE7', '\uFEE8'}); // Noon
        m.put('\u0647', new char[]{'\uFEE9', '\uFEEA', '\uFEEB', '\uFEEC'}); // Heh
        m.put('\u06C1', new char[]{'\uFBA6', '\uFBA7', '\uFBA8', '\uFBA9'}); // Heh Goal
        m.put('\u064A', new char[]{'\uFEF1', '\uFEF2', '\uFEF3', '\uFEF4'}); // Arabic Yeh
        m.put('\u06CC', new char[]{'\uFBFC', '\uFBFD', '\uFBFE', '\uFBFF'}); // Persian Farsi Yeh
        return m;
    }
}
