package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.util.ControlledDocument;
import com.hnp.privatechatbot.dto.CatalogEntry;
import org.springframework.ai.document.Document;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Deterministic, offline cover extraction shared by live ingestion and backfill. */
final class CatalogExtractor {
    static final Map<String,String> TYPES = Map.of(
            "TENDER", "مناقصه", "CONTRACT", "قرارداد", "POLICY", "آیین نامه",
            "PROCEDURE", "دستورالعمل", "LETTER", "نامه", "SOFTWARE", "نرم افزار",
            "EQUIPMENT", "تجهیزات", "OTHER", "سند");
    static final Pattern TE = Pattern.compile("(?i)(?<![a-z0-9])te[\\s_–—-]*([0-9]{2,12})(?![0-9])");
    private static final Pattern REV = Pattern.compile("(?i)rev(?:ision)?[ ._-]*(\\d{1,6})");
    private static final Pattern NUMBER = Pattern.compile(
            "(?:شماره|کد)\\s*(?:مناقصه|قرارداد|سند|نامه|دستورالعمل|تجهیز)\\s*[:：]?\\s*([a-z0-9][a-z0-9_/-]{1,79})");
    private static final Pattern CONTROLLED_NUMBER = Pattern.compile(
            "(?:شماره|کد)\\s*(?:مدرک|فرم|روش اجرایی|نظام[\\s\\u200c]?نامه|دستورالعمل کاری|آیین[\\s\\u200c]?نامه)\\s*[:：]?\\s*"
                    + "([a-z]{1,8}(?:[-_/][a-z]{1,6}){0,3}[-_/]\\d{1,6}(?:[-_/]\\d{1,3})?)(?![a-z0-9])");
    private static final Pattern SUBJECT = Pattern.compile(
            "(?:موضوع|عنوان)(?:\\s+(?:مناقصه|قرارداد|نامه|سند|پیمان|دستورالعمل))?\\s*[:：]\\s*(.{4,350}?)"
                    + "(?=\\s+(?:کد مدرک|برآورد اولیه|شماره بازنگری|شماره مناقصه|تاریخ[: ])|$)");
    private static final Pattern REVERSED_HEADER = Pattern.compile(
            "(?i)\\bTE(?:-[a-z][a-z0-9_]{0,30}){1,8}-(\\p{Nd}{3,12})(?=\\s*شماره\\s*مناقصه)");
    private static final Pattern FIELD = Pattern.compile(
            "(?m)^\\s*(تاریخ|مهلت ارسال پیشنهاد|کارفرما|مبلغ تضمین|واحد صادرکننده|شماره بازنگری)\\s*[:：]\\s*([^\\r\\n]{1,140})$");
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private CatalogExtractor() {}

    /** Keep canonical display digits separate from lookup keys. */
    static String key(String number) {
        String folded = RagLookup.fold(number).strip();
        var te = TE.matcher(folded);
        if (te.matches()) folded = te.group(1);
        // Codes such as IMS/PR/005 and IMS-PR-005 name the same document.
        if (ControlledDocument.isCode(folded)) folded = folded.replace('/', '-');
        return folded.replaceAll("[\\s_–—-]", "").replaceFirst("^0+(?=[0-9])", "");
    }

    /** Normalize only recognized tender forms, retaining the zero padding present in the evidence. */
    static String tenderNumber(String text) {
        var match = TE.matcher(RagLookup.fold(text));
        return match.find() ? "TE-" + match.group(1) : "";
    }

    /** Correct only a scrambled document header backed by the filename and the same digit multiset. */
    static String repairHeader(String filename, String text) {
        if (!filename.toLowerCase(Locale.ROOT).endsWith(".pdf")) return text;
        String te = tenderNumber(filename);
        if (te.isEmpty()) return text;
        String digits = te.substring(3);
        return REVERSED_HEADER.matcher(text).replaceAll(m -> {
            String found = RagLookup.fold(m.group(1));
            if (!java.util.Arrays.equals(found.chars().sorted().toArray(), digits.chars().sorted().toArray())) {
                return m.group();
            }
            return te + " ";
        });
    }

    /** Interpret one file, never its neighbors. Do not copy arbitrary directory rows into metadata. */
    static CatalogEntry extract(long id, String filename, int count, List<Document> cover) {
        String title = filename.replaceFirst("\\.[a-zA-Z0-9]+$", "");
        String number = tenderNumber(title);
        String type = number.isEmpty() ? classify(title) : "TENDER";
        var rev = REV.matcher(title);
        String revision = rev.find() ? rev.group(1) : "";
        var code = number.isEmpty() ? ControlledDocument.codeIn(title) : null;
        if (code != null) {
            number = code.number();
            if (revision.isEmpty()) revision = code.revision();
            String byCode = ControlledDocument.typeOf(number);
            if (!byCode.isEmpty() && !type.equals("TENDER")) type = byCode;
        }
        if (revision.isEmpty()) revision = ControlledDocument.revisionIn(title);
        String subject = "", location = "";
        int confidence = 0;
        for (Document chunk : cover) {
            String rawText = stripContextHeader(chunk);
            String text = repairHeader(filename, rawText);
            String folded = RagLookup.fold(text);
            String place = location(chunk);
            if (type.equals("OTHER") && text.contains("مناقصه") && !tenderNumber(text).isEmpty()) type = "TENDER";
            if (type.equals("OTHER")) type = classify(text.substring(0, Math.min(180, text.length())));
            if (number.isEmpty()) {
                if (type.equals("TENDER")) number = tenderNumber(text);
                var labeledNumber = NUMBER.matcher(folded);
                if (number.isEmpty() && labeledNumber.find()) number = labeledNumber.group(1).toUpperCase(Locale.ROOT);
                // "Document code" is also printed on tender and contract templates, where it is not the number.
                if (number.isEmpty() && !Set.of("TENDER", "CONTRACT", "LETTER").contains(type)) {
                    var controlled = CONTROLLED_NUMBER.matcher(folded);
                    if (controlled.find()) number = controlled.group(1).toUpperCase(Locale.ROOT);
                }
                if (!number.isBlank()) location = place;
            }
            var labeled = SUBJECT.matcher(text);
            if (labeled.find() && !labeled.group(1).matches("^(?:اجرای?\\s*)?محل\\s*(?:اجرای?)?.*")) {
                subject = labeled.group(1).strip();
                location = place;
                confidence = 95;
                break;
            }
            if (subject.isEmpty() && type.equals("TENDER") && !number.isEmpty() && folded.contains(RagLookup.fold(number))) {
                String[] lines = text.split("\\R");
                for (int i = 1; i < lines.length; i++) {
                    if (!RagLookup.fold(lines[i]).contains(RagLookup.fold(number))) continue;
                    String line = lines[i - 1].strip();
                    if (line.length() < 5 || line.length() > 350 || line.contains("شماره")) continue;
                    subject = coverTitle(line);
                    location = place;
                    confidence = 65;
                    break;
                }
            }
        }
        var fields = new LinkedHashMap<String,String>();
        for (Document chunk : cover) {
            var match = FIELD.matcher(stripContextHeader(chunk));
            while (match.find()) fields.putIfAbsent(match.group(1), match.group(2).strip());
        }
        if (revision.isEmpty()) {
            String value = fields.getOrDefault("شماره بازنگری", "");
            if (value.length() <= 50) revision = value;
        }
        String keywords = typeName(type) + " " + number;
        return new CatalogEntry(id, filename, count, type, number, key(number), title, subject, revision,
                subject, keywords.strip(), JSON.valueToTree(fields).toString(), confidence, false, location);
    }

    /** Repair visual-order fragments only when all action, object and discipline anchors are present. */
    private static String coverTitle(String line) {
        // A visual PDF run can join adjacent right-to-left spans at the object and verb boundaries.
        var spans = Pattern.compile("^(.{2,100}?)\\s+([A-Z]{2,12})و\\s+([A-Z]{2,12})\\s+های\\s+([^،,]{1,60})[،,]ی?\\s+"
                + "(.{2,90}?)(بخش|قسمت|واحد)ها(تکمیل|اجرای|انجام)\\s+(فعالیت|عملیات|کار)(.{2,60} و)$").matcher(line);
        if (spans.matches()) {
            return spans.group(9) + " " + spans.group(7) + " " + spans.group(8) + "‌های "
                    + spans.group(5).strip() + " " + spans.group(6) + "‌های " + spans.group(4) + "، "
                    + spans.group(3) + " و " + spans.group(2) + " " + spans.group(1);
        }
        return line;
    }

    /** Match the more specific categories before generic correspondence. */
    private static String classify(String text) {
        String folded = RagLookup.fold(text).replace('‌', ' ').strip();
        // "روش اجرایی مدیریت قراردادها" is a procedure about contracts, not a contract.
        for (var controlled : ControlledDocument.NAMES.entrySet()) {
            if (folded.startsWith(controlled.getValue())) return controlled.getKey();
        }
        for (String type : List.of("TENDER","CONTRACT","POLICY")) {
            if (folded.contains(TYPES.get(type))) return type;
        }
        for (var controlled : ControlledDocument.NAMES.entrySet()) {
            // "Form" alone is too common inside other names.
            if (!controlled.getKey().equals("FORM") && folded.contains(controlled.getValue())) return controlled.getKey();
        }
        for (String type : List.of("PROCEDURE","SOFTWARE","EQUIPMENT","LETTER")) {
            if (folded.contains(TYPES.get(type))) return type;
        }
        return "OTHER";
    }

    /** Name of a type that extraction can assign. Types created by the administrator are shown as a document. */
    static String typeName(String type) {
        return TYPES.getOrDefault(type, ControlledDocument.NAMES.getOrDefault(type, TYPES.get("OTHER")));
    }

    /**
     * The passage without the document title in its context header. The header names an unnumbered document by its
     * title, which is the file name until an administrator changes it. Numbers, subjects and section paths stay.
     */
    static String withoutTitle(Document doc, String text) {
        Object stored = doc.getMetadata().get("context_header");
        String header = stored == null ? "" : stored.toString();
        if (header.length() < 2 || !text.startsWith(header)) return text;
        int separator = header.indexOf(" | ");
        int end = separator < 0 ? header.length() - 1 : separator;
        String head = header.substring(1, end);
        String type = java.util.stream.Stream.concat(TYPES.values().stream(), ControlledDocument.NAMES.values().stream()).filter(name -> head.equals(name) || head.startsWith(name + " "))
                .max(java.util.Comparator.comparingInt(String::length)).orElse("");
        String identity = head.substring(type.length()).strip();
        String source = String.valueOf(doc.getMetadata().getOrDefault("source", ""));
        String fileTitle = source.replaceFirst("\\.[a-zA-Z0-9]+$", "").strip();
        // A long title is stored shortened, with an ellipsis at the end.
        boolean isTitle = !fileTitle.isEmpty() && fileTitle.startsWith(identity.replaceFirst("…$", "").strip());
        boolean isNumber = !identity.contains(" ") && identity.chars().anyMatch(Character::isDigit);
        if (identity.isEmpty() || !tenderNumber(identity).isEmpty() || (isNumber && !isTitle)) return text;
        return "[" + (type.isEmpty() ? TYPES.get("OTHER") : type) + header.substring(end) + text.substring(header.length());
    }

    /** Strips any prepended contextual embedding header stored in {@code metadata.context_header}. */
    static String stripContextHeader(Document doc) {
        if (doc == null || doc.getText() == null) {
            return "";
        }
        String text = doc.getText();
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object headerObj = meta.get("context_header");
            if (headerObj != null) {
                String header = headerObj.toString();
                if (!header.isEmpty() && text.startsWith(header)) {
                    text = text.substring(header.length()).stripLeading();
                }
            }
        }
        return text;
    }

    /** Preserve page or chunk provenance for generated catalog citations. */
    static String location(Document doc) {
        var meta = doc.getMetadata();
        if (meta.get("unit_label") != null) return meta.get("unit_label").toString();
        if (meta.get("page") != null) return "صفحه " + meta.get("page");
        return "بخش " + (Integer.parseInt(meta.getOrDefault("chunk_index", 0).toString()) + 1);
    }
}
