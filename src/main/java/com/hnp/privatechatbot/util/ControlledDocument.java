package com.hnp.privatechatbot.util;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Naming rules of controlled management system documents (IMS), such as {@code IMS-PR-005-R2 روش اجرایی خرید.docx}.
 * A code has at least two letter segments and a number, so tender numbers and ordinary words never match.
 */
public final class ControlledDocument {

    /** Types added by Flyway V11, by code. The administrator can rename them or delete them. */
    public static final Map<String, String> NAMES = names();

    private static final String LETTERS = "[A-Z]{2,5}(?:[-_/][A-Z]{1,5}){1,3}";
    private static final Pattern CODE = Pattern.compile("(?<![A-Za-z0-9])(?!TE[-_/])(" + LETTERS + "[-_/]\\d{1,6}(?:[-_/]\\d{1,3})?)"
            + "(?:[-_ ]*(?:Rev|REV|R|V)[-_. ]?(\\d{1,3}))?(?![A-Za-z0-9])");
    private static final Pattern FULL = Pattern.compile("(?i)" + LETTERS + "[-_/]\\d{1,6}(?:[-_/]\\d{1,3})?");
    private static final Pattern REVISION = Pattern.compile("(?:ویرایش|بازنگری|تجدید نظر|نسخه)[\\s_-]*(?:شماره)?[\\s:：_-]*(\\d{1,3})(?!\\d)");
    private static final Pattern ATTACHMENT = Pattern.compile("پیوست|ضمیمه|(?i:annex|appendix|attachment)");
    private static final Map<String, String> SEGMENTS = Map.ofEntries(
            Map.entry("PR", "IMS_PROCEDURE"), Map.entry("PROC", "IMS_PROCEDURE"),
            Map.entry("WI", "WORK_INSTRUCTION"),
            Map.entry("FR", "FORM"), Map.entry("FO", "FORM"), Map.entry("FM", "FORM"), Map.entry("FORM", "FORM"),
            Map.entry("MA", "MANUAL"), Map.entry("MN", "MANUAL"), Map.entry("QM", "MANUAL"));

    /** A document code found in a file name. {@code revision} is empty when the code carries none. */
    public record Code(String number, String revision) {
    }

    private ControlledDocument() {
    }

    private static Map<String, String> names() {
        Map<String, String> names = new LinkedHashMap<>();
        // A longer name comes before a name that it contains.
        names.put("WORK_INSTRUCTION", "دستورالعمل کاری");
        names.put("IMS_PROCEDURE", "روش اجرایی");
        names.put("MANUAL", "نظام نامه");
        names.put("FORM", "فرم");
        return java.util.Collections.unmodifiableMap(names);
    }

    /** The code in a file title, or null. Letter case matters, because ordinary words are rarely written in capitals. */
    public static Code codeIn(String title) {
        var match = CODE.matcher(digits(title));
        return match.find() ? new Code(match.group(1).replace('_', '-').replace('/', '-'),
                match.group(2) == null ? "" : match.group(2)) : null;
    }

    /** True for a complete code with at least two letter segments, in any letter case. */
    public static boolean isCode(String number) {
        return number != null && FULL.matcher(number.strip()).matches()
                && !number.strip().toUpperCase(Locale.ROOT).startsWith("TE-");
    }

    /** Type of a code such as {@code IMS-PR-005}, or an empty text. */
    public static String typeOf(String code) {
        for (String segment : code.toUpperCase(Locale.ROOT).split("[-_/]")) {
            String type = SEGMENTS.get(segment);
            if (type != null) return type;
        }
        return "";
    }

    /** Revision written in words, for example {@code ویرایش ۳}. */
    public static String revisionIn(String title) {
        var match = REVISION.matcher(digits(title).replace('\u200C', ' '));
        return match.find() ? match.group(1) : "";
    }

    /** An attachment carries the number of its main document but never replaces it. */
    public static boolean isAttachment(String title) {
        return ATTACHMENT.matcher(title == null ? "" : title).find();
    }

    private static String digits(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            out.append(Character.isDigit(c) ? Character.forDigit(Character.digit(c, 10), 10) : c);
        }
        return out.toString();
    }
}
