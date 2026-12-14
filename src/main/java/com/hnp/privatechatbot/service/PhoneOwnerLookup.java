package com.hnp.privatechatbot.service;

import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Resolve simple phone ownership questions only for verified directory layouts. */
final class PhoneOwnerLookup {
    private static final Pattern QUESTION = Pattern.compile(
            "^(?:لطفا\\s+)?(?:شماره\\s*)?(?:(?:تلفن|موبایل|همراه)\\s*)?[+\\p{Nd} -]{10,20}\\s*"
                    + "(?:مال\\s*کیه|متعلق\\s*به\\s*(?:کیه|چه کسی است)|برای\\s*کیه|واسه\\s*کیه)[؟?!. ]*$");
    private static final Pattern EMPLOYEE_HEADER = Pattern.compile(
            "کد پرسنلی(?: کارمند)? نام و نام خانوادگی(?: کارمند)? تلفن همراه(?: کارمند)? \\S+ ملی");
    private static final String NAME = "[\\p{L}\\p{M}‌]+(?:[ -][\\p{L}\\p{M}‌]+){0,7}";
    private static final Pattern EMPLOYEE = Pattern.compile(
            "^(?:\\S+ )?\\p{Nd}+ (" + NAME + ") (\\+?\\p{Nd}{10,14}) \\p{Nd}{8,10}$");
    private static final Pattern CONTACT = Pattern.compile("^(" + NAME + ") (\\+?\\p{Nd}{10,14})$");

    private PhoneOwnerLookup() {}

    /** Match a standalone lookup without swallowing a second request in the same question. */
    static boolean isQuestion(String question) {
        return QUESTION.matcher(question.strip()).matches();
    }

    /** Never guess column positions or reveal neighboring employee identifiers. */
    static String answer(List<Document> matches, RagLookup lookup, String header) {
        var rows = matches.stream().flatMap(doc -> doc.getText().lines()).map(String::strip).distinct().limit(2).toList();
        if (rows.size() != 1) return "چند ردیف برای این شماره پیدا شد و نام صاحب شماره مشخص نیست.";
        String source = String.valueOf(matches.getFirst().getMetadata().get("source")).toLowerCase(Locale.ROOT);
        if (!source.endsWith(".xlsx") && !source.endsWith(".xls")) return null;
        String columns = header.replace('ي', 'ی').replace('ك', 'ک').replace('‌', ' ').replaceAll("\\s+", " ").strip();
        Pattern layout;
        if (EMPLOYEE_HEADER.matcher(columns).find()) {
            layout = EMPLOYEE;
        } else if (columns.matches("(?:.* )?نام(?: و نام خانوادگی)? (?:شماره )?(?:تلفن|موبایل|همراه|تلفن همراه)")) {
            layout = CONTACT;
        } else {
            return null;
        }
        var record = layout.matcher(rows.getFirst());
        if (!record.matches() || !lookup.identifier().matcher(RagLookup.fold(record.group(2))).matches()) {
            return "نام صاحب این شماره از ستون تلفن قابل تشخیص نیست.";
        }
        return "این شماره متعلق به " + record.group(1) + " است.";
    }
}
