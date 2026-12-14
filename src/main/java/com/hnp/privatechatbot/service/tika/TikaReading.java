package com.hnp.privatechatbot.service.tika;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Structured representation of an Apache Tika 4.1 XHTML ({@code /tika/xml}) response,
 * streamed through an XXE-hardened SAX parser into logical document units:
 * <ul>
 *   <li><b>PDF:</b> one {@link Kind#PAGE} unit per {@code <div class="page">}, with any Tesseract OCR
 *       output captured separately inside {@code <div class="ocr">}.</li>
 *   <li><b>Presentation:</b> one {@link Kind#SLIDE} unit per {@code <div class="slide-content">}.</li>
 *   <li><b>Spreadsheet:</b> one {@link Kind#SHEET} unit per {@code <div class="sheet">}, capturing
 *       its worksheet title from the first {@code <h1>}.</li>
 *   <li><b>Word / Text / Image:</b> {@link Kind#WHOLE} (unit 0).</li>
 * </ul>
 *
 * @param contentType MIME type reported by Tika's {@code Content-Type} metadata tag
 * @param pages       page count reported by {@code xmpTPg:NPages}, or 0 when absent
 * @param ocrBlocks   number of {@code <div class="ocr">} blocks encountered in the response
 * @param units       extracted document units in reading order
 * @param partial     true when extraction stopped at {@code maxCharacters}
 * @param characters  total character count retained across all units
 */
public record TikaReading(
        String contentType,
        int pages,
        int ocrBlocks,
        List<Unit> units,
        boolean partial,
        long characters
) {

    /** Logical structural boundary within an extracted document. */
    public enum Kind { PAGE, SLIDE, SHEET, WHOLE }

    /**
     * One page, slide, worksheet, or whole-document block.
     *
     * @param number 1-based unit number, or 0 for {@link Kind#WHOLE}
     * @param kind   unit type
     * @param label  worksheet name for spreadsheets, otherwise null
     * @param layer  embedded digital text layer (e.g., PDF text layer)
     * @param ocr    text recognized via Tesseract OCR
     */
    public record Unit(int number, Kind kind, String label, String layer, String ocr) {
        public boolean isEmpty() {
            return (layer == null || layer.isBlank()) && (ocr == null || ocr.isBlank());
        }

        /** Builds a Persian citation location label for UI display (e.g., "صفحه ۳", "اسلاید ۲"). */
        public String toPersianLocationLabel() {
            return switch (kind) {
                case PAGE -> number > 0 ? "صفحه " + number : "";
                case SLIDE -> number > 0 ? "اسلاید " + number : "";
                case SHEET -> (label != null && !label.isBlank())
                        ? "شیت " + label
                        : (number > 0 ? "شیت " + number : "");
                case WHOLE -> "";
            };
        }
    }

    /** Indicates Tika returned a body that could not be parsed as valid XHTML. */
    public static final class MalformedAnswer extends IOException {
        public MalformedAnswer(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Streams and parses Tika's XHTML response up to {@code maxCharacters}. */
    public static TikaReading parse(InputStream xhtml, long maxCharacters) throws IOException {
        Collector collector = new Collector(maxCharacters);
        try {
            secureParser().parse(new InputSource(xhtml), collector);
        } catch (SAXException e) {
            if (!collector.partial) {
                throw new MalformedAnswer("Tika response is not valid XHTML: " + e.getMessage(), e);
            }
        }
        return collector.reading();
    }

    /** Creates an XML parser hardened against DOCTYPE declarations and external entity (XXE) resolution. */
    private static SAXParser secureParser() throws IOException {
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            return factory.newSAXParser();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Unable to configure secure SAX XML parser", e);
        }
    }

    private static final class Collector extends DefaultHandler {

        private static final class LimitReached extends SAXException {
            LimitReached() {
                super("maxCharacters reached");
            }
        }

        private static final Set<String> BLOCK_ELEMENTS = Set.of(
                "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr",
                "br", "table", "ul", "ol", "pre", "blockquote", "section", "article", "title"
        );
        private static final Set<String> TABLE_CELLS = Set.of("td", "th");

        private final long maxCharacters;
        private final List<UnitBuilder> units = new ArrayList<>();
        private final UnitBuilder whole = new UnitBuilder(0, Kind.WHOLE);
        private final List<String> openDivMarkers = new ArrayList<>();

        private UnitBuilder current;
        private boolean inOcr;
        private boolean inHead;
        private boolean wantSheetLabel;
        private String contentType;
        private int pages;
        private int ocrBlocks;
        private long characters;
        private boolean partial;
        private int pageCount;
        private int slideCount;
        private int sheetCount;
        private boolean inSheetCell;

        Collector(long maxCharacters) {
            this.maxCharacters = maxCharacters;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) {
            String name = localName.isEmpty() ? qName : localName;
            switch (name) {
                case "td", "th" -> inSheetCell = current != null && current.kind == Kind.SHEET;
                case "head" -> inHead = true;
                case "meta" -> handleMeta(attributes.getValue("name"), attributes.getValue("content"));
                case "div" -> handleOpenDiv(attributes.getValue("class"));
                case "h1" -> {
                    if (current != null && current.kind == Kind.SHEET && current.label == null) {
                        wantSheetLabel = true;
                    }
                }
                default -> {
                }
            }
        }

        private void handleMeta(String name, String content) {
            if (name == null || content == null) {
                return;
            }
            if ("Content-Type".equals(name) && contentType == null) {
                contentType = content;
            } else if ("xmpTPg:NPages".equals(name)) {
                try {
                    pages = Integer.parseInt(content.trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }

        private void handleOpenDiv(String cssClass) {
            String marker = "";
            if (current == null && cssClass != null) {
                switch (cssClass) {
                    case "page" -> marker = openUnit(new UnitBuilder(++pageCount, Kind.PAGE));
                    case "slide-content" -> marker = openUnit(new UnitBuilder(++slideCount, Kind.SLIDE));
                    case "sheet" -> marker = openUnit(new UnitBuilder(++sheetCount, Kind.SHEET));
                    default -> {
                    }
                }
            }
            if ("ocr".equals(cssClass) && !inOcr) {
                inOcr = true;
                ocrBlocks++;
                marker = "ocr";
            }
            openDivMarkers.add(marker);
        }

        private String openUnit(UnitBuilder unit) {
            current = unit;
            units.add(unit);
            return "unit";
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            String name = localName.isEmpty() ? qName : localName;
            if ("head".equals(name)) {
                inHead = false;
                return;
            }
            if ("h1".equals(name)) {
                wantSheetLabel = false;
            }
            UnitBuilder target = current == null ? whole : current;
            if (BLOCK_ELEMENTS.contains(name)) {
                if (inSheetCell) target.space(inOcr);
                else target.breakLine(inOcr);
            } else if (TABLE_CELLS.contains(name)) {
                inSheetCell = false;
                target.space(inOcr);
            }
            if ("div".equals(name) && !openDivMarkers.isEmpty()) {
                String closed = openDivMarkers.removeLast();
                if ("unit".equals(closed)) {
                    current = null;
                } else if ("ocr".equals(closed)) {
                    inOcr = false;
                }
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) throws LimitReached {
            if (inHead) {
                return;
            }
            if (wantSheetLabel && current != null) {
                current.labelText.append(ch, start, length);
                return;
            }
            long room = maxCharacters - characters;
            if (room <= 0) {
                partial = true;
                throw new LimitReached();
            }
            int kept = (int) Math.min(length, room);
            // Embedded cell line breaks must not turn a single record into unrelated rows.
            if (inSheetCell) {
                String cell = new String(ch, start, kept).replace('\n', ' ').replace('\r', ' ');
                current.append(cell.toCharArray(), 0, kept, inOcr);
            } else {
                (current == null ? whole : current).append(ch, start, kept, inOcr);
            }
            characters += kept;
            if (kept < length) {
                partial = true;
                throw new LimitReached();
            }
        }

        TikaReading reading() {
            List<Unit> built = new ArrayList<>();
            Unit wholeUnit = whole.build();
            if (!wholeUnit.isEmpty()) {
                built.add(wholeUnit);
            }
            for (UnitBuilder ub : units) {
                Unit u = ub.build();
                if (!u.isEmpty()) {
                    built.add(u);
                }
            }
            return new TikaReading(contentType, pages, ocrBlocks, List.copyOf(built), partial, characters);
        }
    }

    private static final class UnitBuilder {
        final int number;
        final Kind kind;
        String label;
        final StringBuilder labelText = new StringBuilder();
        final StringBuilder layer = new StringBuilder();
        final StringBuilder ocr = new StringBuilder();

        UnitBuilder(int number, Kind kind) {
            this.number = number;
            this.kind = kind;
        }

        void append(char[] ch, int start, int length, boolean inOcr) {
            (inOcr ? ocr : layer).append(ch, start, length);
        }

        void breakLine(boolean inOcr) {
            StringBuilder text = inOcr ? ocr : layer;
            if (!text.isEmpty() && text.charAt(text.length() - 1) != '\n') {
                text.append('\n');
            }
        }

        void space(boolean inOcr) {
            StringBuilder text = inOcr ? ocr : layer;
            if (!text.isEmpty() && !Character.isWhitespace(text.charAt(text.length() - 1))) {
                text.append(' ');
            }
        }

        Unit build() {
            String name = labelText.toString().strip();
            label = name.isEmpty() ? null : (name.length() > 255 ? name.substring(0, 255) : name);
            return new Unit(number, kind, label, tidy(layer), tidy(ocr));
        }

        private static String tidy(StringBuilder text) {
            StringBuilder out = new StringBuilder(text.length());
            for (String line : text.toString().split("\n")) {
                String collapsed = line.replaceAll("[ \\t\\x0B\\f\\r\\u00A0]+", " ").strip();
                if (!collapsed.isEmpty()) {
                    if (!out.isEmpty()) {
                        out.append('\n');
                    }
                    out.append(collapsed);
                }
            }
            return out.toString();
        }
    }
}
