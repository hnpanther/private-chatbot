package com.hnp.privatechatbot.service;

import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Builds bounded text searches and isolates matching records in older multi-row chunks. */
record RagLookup(Pattern identifier, List<String> words, List<String> numbers) {
    RagLookup(Pattern identifier, List<String> words) {
        this(identifier, words, List.of());
    }

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{Nd}]+");
    private static final Pattern MOBILE = Pattern.compile(
            "(?<![0-9])(?:(?:\\+?98|0098|0)[ -]?)?(9[0-9]{2}[ -]?[0-9]{3}[ -]?[0-9]{4})(?![0-9])");
    private static final Pattern NUMBER = Pattern.compile("(?<![0-9])[0-9]{6,20}(?![0-9])");
    private static final Pattern CODE = Pattern.compile("(?:کد|شماره|شناسه)\\s*(?:پرسنلی|ملی|کارمندی)\\s*[:#]?\\s*([0-9]{1,20})(?![0-9])");
    /** A long number next to these words is an amount or a date, not a record identifier. */
    private static final Pattern QUANTITY_BEFORE = Pattern.compile(
            "(?:مبلغ|قیمت|بودجه|هزینه|ارزش|برآورد|سقف|معادل|بیش از|کمتر از|بیشتر از|تاریخ|مورخ|مهلت|amount|price|cost|budget|date)\\s*[:=]?\\s*$");
    private static final Pattern QUANTITY_AFTER = Pattern.compile(
            "^\\s*(?:ریال|تومان|تومن|دلار|یورو|درهم|هزار|میلیون|میلیارد|درصد|متر|کیلو|عدد|نفر|rials?|irr|usd|eur|dollars?|euros?)");
    /** Labels written by {@link TabularTable#knowledgeChunks}. Row batches there always start with the header. */
    private static final Pattern HEADED_ROWS = Pattern.compile("^کاربرگ \\d+ \\| ردیف .*");
    private static final String TABLE_PROFILE = "خلاصه جدول";
    /** Metadata key carrying the column names of the rows kept by {@link #matchingRows}. */
    static final String SHEET_HEADER = "sheet_header";
    private static final Set<String> STOP = Set.of(("""
            از به در با که را رو من ما این آن هم یا بر تا یک هر برای درباره مورد لطفا توضیح بده بگو کن
            چیست چیه چی چه چگونه چطور می شود است هست دارد داره ها های میشه اطلاعات بیشتر بهم برام
            شماره تلفن موبایل همراه مال کیه کی متعلق نام شخص پیدا کنید کدام کسی میخوام میکنی بفرست
            سوال کنم میخواهم لطفن روش دارم میدی بدهید بگویید چطوری روال
            اون همین همون همان ادامه قبلی موردش اش سند فایل اسناد راهنمایی آقای خانم سلام منو برامون
            the and for how what who are can you please tell about
            """).trim().split("\\s+"));

    /** Use only digits from the request when constructing a shared Java and PostgreSQL regex. */
    static RagLookup parse(String question, String query) {
        String normalized = fold(question);
        var code = CODE.matcher(normalized);
        if (code.find()) return exact(code.group(1), code.group(1));
        var phone = MOBILE.matcher(normalized);
        if (phone.find()) {
            String digits = phone.group(1).replaceAll("[ -]", "");
            return exact("(?:(?:\\+?98|0098|0)[ -]?)?" + digits.substring(0, 3)
                    + "[ -]?" + digits.substring(3, 6) + "[ -]?" + digits.substring(6),
                    digits.substring(0, 3), digits.substring(3, 6), digits.substring(6));
        }
        var number = NUMBER.matcher(normalized);
        while (number.find()) {
            boolean quantity = QUANTITY_BEFORE.matcher(normalized.substring(0, number.start())).find()
                    || QUANTITY_AFTER.matcher(normalized.substring(number.end())).find();
            if (!quantity) return exact(number.group(), number.group());
        }
        List<String> words = tokens(fold(query)).filter(w -> w.length() >= 2 && w.length() <= 64)
                .filter(w -> !STOP.contains(w) && w.chars().anyMatch(Character::isLetter))
                .distinct().limit(8).toList();
        return new RagLookup(null, words);
    }

    /** Prevent a shorter identifier from matching a substring of a longer record. The numbers are looked up in the index. */
    private static RagLookup exact(String expression, String... numbers) {
        return new RagLookup(Pattern.compile("(?<![0-9])" + expression + "(?![0-9])"), List.of(), List.of(numbers));
    }

    /** Keep letter and digit folding consistent with the indexed PostgreSQL expression. */
    static String fold(String text) {
        StringBuilder out = new StringBuilder();
        for (char c : text.toLowerCase(Locale.ROOT).toCharArray()) {
            out.append(switch (c) {
                case 'ك' -> 'ک';
                case 'ى', 'ي' -> 'ی';
                default -> Character.isDigit(c) ? Character.forDigit(Character.digit(c, 10), 10) : c;
            });
        }
        return out.toString();
    }

    /** Split on punctuation and Persian half spaces. */
    private static Stream<String> tokens(String text) {
        return WORD.matcher(text).results().map(m -> m.group());
    }

    /** A single shared word in a longer question is weak evidence unless it names the document. */
    Document keywordPassage(Document doc) {
        if (identifier == null && words.size() > 1) {
            String source = String.valueOf(doc.getMetadata().getOrDefault("source", ""));
            boolean named = tokens(fold(source)).anyMatch(words::contains);
            if (!named && tokens(fold(doc.getText())).filter(words::contains).distinct().limit(2).count() < 2) {
                return null;
            }
        }
        return matchingRows(doc);
    }

    /**
     * Never pass adjacent records to the model or the citation preview during a lookup.
     * Questions name columns as well as values, so words found in the header count as answered by the layout.
     */
    Document matchingRows(Document doc) {
        String source = String.valueOf(doc.getMetadata().get("source")).toLowerCase(Locale.ROOT);
        if (identifier == null && !source.endsWith(".xlsx") && !source.endsWith(".xls")) return doc;
        String label = String.valueOf(doc.getMetadata().getOrDefault("unit_label", ""));
        // The profile holds sheet statistics rather than records, so filtering its lines would destroy it.
        if (identifier == null && label.equals(TABLE_PROFILE)) return doc;
        List<String> lines = doc.getText().lines().toList();
        boolean headed = lines.size() > 1 && HEADED_ROWS.matcher(label).matches();
        String header = headed ? lines.getFirst() : "";
        List<String> records = headed ? lines.subList(1, lines.size()) : lines;

        List<String> rows;
        if (identifier != null) {
            rows = records.stream().filter(line -> identifier.matcher(fold(line)).find()).toList();
        } else {
            if (words.isEmpty()) return null;
            Set<String> columns = tokens(fold(header)).collect(Collectors.toSet());
            List<String> values = words.stream().filter(word -> !columns.contains(word)).toList();
            // Only column names were asked for, so every record in this batch is relevant.
            if (values.isEmpty()) return doc;
            rows = bestRows(records, values);
        }
        if (rows.isEmpty()) return null;
        var metadata = new java.util.LinkedHashMap<>(doc.getMetadata());
        if (headed) metadata.put(SHEET_HEADER, header);
        return doc.mutate().metadata(metadata).text(String.join("\n", rows)).build();
    }

    /**
     * Prefers records holding every requested value. Otherwise keeps the closest records, which must share
     * at least two values and half of the request, so one common word never exposes unrelated records.
     */
    private static List<String> bestRows(List<String> records, List<String> values) {
        int required = values.size() == 1 ? 1 : Math.max(2, (values.size() + 1) / 2);
        int best = 0;
        var kept = new java.util.ArrayList<String>();
        for (String record : records) {
            Set<String> present = tokens(fold(record)).collect(Collectors.toSet());
            int shared = (int) values.stream().filter(present::contains).count();
            if (shared < required || shared < best) continue;
            if (shared > best) {
                kept.clear();
                best = shared;
            }
            kept.add(record);
        }
        return kept;
    }
}
