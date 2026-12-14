package com.hnp.privatechatbot.service;

import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Builds bounded text searches and isolates matching records in older multi-row chunks. */
record RagLookup(Pattern identifier, List<String> words) {
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{Nd}]+");
    private static final Pattern MOBILE = Pattern.compile(
            "(?<![0-9])(?:(?:\\+?98|0098|0)[ -]?)?(9[0-9]{2}[ -]?[0-9]{3}[ -]?[0-9]{4})(?![0-9])");
    private static final Pattern NUMBER = Pattern.compile("(?<![0-9])[0-9]{6,20}(?![0-9])");
    private static final Pattern CODE = Pattern.compile("(?:کد|شماره|شناسه)\\s*(?:پرسنلی|ملی|کارمندی)\\s*[:#]?\\s*([0-9]{1,20})(?![0-9])");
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
        if (code.find()) return exact(code.group(1));
        var phone = MOBILE.matcher(normalized);
        if (phone.find()) {
            String digits = phone.group(1).replaceAll("[ -]", "");
            return exact("(?:(?:\\+?98|0098|0)[ -]?)?" + digits.substring(0, 3)
                    + "[ -]?" + digits.substring(3, 6) + "[ -]?" + digits.substring(6));
        }
        var number = NUMBER.matcher(normalized);
        if (number.find()) return exact(number.group());
        List<String> words = tokens(fold(query)).filter(w -> w.length() >= 2 && w.length() <= 64)
                .filter(w -> !STOP.contains(w) && w.chars().anyMatch(Character::isLetter))
                .distinct().limit(8).toList();
        return new RagLookup(null, words);
    }

    /** Prevent a shorter identifier from matching a substring of a longer record. */
    private static RagLookup exact(String expression) {
        return new RagLookup(Pattern.compile("(?<![0-9])" + expression + "(?![0-9])"), List.of());
    }

    /** Keep letter and digit folding consistent with the indexed PostgreSQL expression. */
    private static String fold(String text) {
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

    /** Never pass adjacent records to the model or the citation preview during a lookup. */
    Document matchingRows(Document doc) {
        String source = String.valueOf(doc.getMetadata().get("source")).toLowerCase(Locale.ROOT);
        if (identifier == null && !source.endsWith(".xlsx") && !source.endsWith(".xls")) return doc;
        String rows = doc.getText().lines().filter(line -> {
            String value = fold(line);
            if (identifier != null) return identifier.matcher(value).find();
            return !words.isEmpty() && tokens(value).collect(Collectors.toSet()).containsAll(words);
        }).collect(Collectors.joining("\n"));
        if (rows.isBlank()) return null;
        return Document.builder().id(doc.getId()).metadata(doc.getMetadata()).text(rows).build();
    }
}
