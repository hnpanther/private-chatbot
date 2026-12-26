package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.CatalogEntry;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a question says about document revisions. Superseded revisions are used only when it names one, asks for an
 * earlier one, or asks for obsolete documents.
 *
 * @param previous  an earlier or obsolete revision is wanted, without a number
 * @param obsolete  the question names obsolete documents as a group
 * @param compare   several revisions are compared, so the valid one is needed as well
 * @param revisions explicitly named revision numbers
 */
record DocumentHistory(boolean previous, boolean obsolete, boolean compare, Set<Integer> revisions) {

    /** Chunk metadata written for every document that is not valid. A missing key means valid. */
    static final String VALIDITY = "validity";
    static final String SUPERSEDED = "SUPERSEDED";
    static final String DRAFT = "DRAFT";
    /** Revision of a superseded document, for the label of its passages. */
    static final String REVISION = "superseded_revision";
    private static final String MARK = "[نسخهٔ منسوخ";

    private static final String WORD = "(?:ویرایش|نسخه|بازنگری|(?<![a-z])rev(?:ision)?)";
    private static final Pattern NUMBERED = Pattern.compile("[-_]?" + WORD + "[ ._-]*(?:شماره\\s*)?\\d{1,3}(?!\\d)"
            + "(?:\\s*(?:و|با|تا|,|،)\\s*(?:" + WORD + "\\s*)?\\d{1,3}(?!\\d))*|(?<=\\d)[-_]r\\d{1,3}(?![a-z0-9])");
    private static final Pattern OBSOLETE = Pattern.compile("منسوخ(?: شده)?|باطل شده|obsolete|superseded");
    private static final Pattern PREVIOUS = Pattern.compile("(?:ویرایش|نسخه|بازنگری)\\s?(?:های|ی)?\\s*(?:قبلی|قبل|پیشین|قدیمی|قدیم|سابق|گذشته)"
            + "|(?:previous|older|old|earlier) (?:revision|version)s?");
    private static final Pattern COMPARE = Pattern.compile("تفاوت|مقایسه|فرق|تغییر|difference|compare|changed?");
    private static final Pattern DIGITS = Pattern.compile("\\d+");

    static DocumentHistory of(String question) {
        String q = normalize(question);
        Set<Integer> revisions = new LinkedHashSet<>();
        var numbered = NUMBERED.matcher(q);
        while (numbered.find()) {
            DIGITS.matcher(numbered.group()).results().forEach(n -> revisions.add(Integer.parseInt(n.group())));
        }
        boolean obsolete = OBSOLETE.matcher(q).find();
        return new DocumentHistory(obsolete || PREVIOUS.matcher(q).find(), obsolete, COMPARE.matcher(q).find(), Set.copyOf(revisions));
    }

    /** Superseded revisions may be read for this question. */
    boolean asked() {
        return previous || !revisions.isEmpty();
    }

    /** Removes the words about revisions, so a revision number is not read as a document number. */
    static String strip(String folded) {
        String rest = NUMBERED.matcher(folded).replaceAll(" ");
        rest = PREVIOUS.matcher(rest).replaceAll(" ");
        return OBSOLETE.matcher(rest).replaceAll(" ").replaceAll("\\s+", " ").strip();
    }

    /** Keeps the revisions of one logical document that the question is about. An unknown revision keeps all of them. */
    List<CatalogEntry> select(List<CatalogEntry> group) {
        List<CatalogEntry> wanted;
        if (!revisions.isEmpty()) {
            wanted = group.stream().filter(e -> revisions.contains(e.revisionNumber())).toList();
        } else if (previous) {
            int latest = group.stream().filter(CatalogEntry::superseded).mapToInt(CatalogEntry::revisionNumber).max().orElse(-1);
            wanted = group.stream().filter(e -> e.superseded() && (obsolete || e.revisionNumber() == latest)).toList();
        } else {
            return group;
        }
        if (wanted.isEmpty()) return group;
        List<CatalogEntry> result = new ArrayList<>(wanted);
        if (compare && revisions.size() < 2) {
            group.stream().filter(e -> !e.superseded() && !wanted.contains(e)).forEach(result::add);
        }
        return result;
    }

    static boolean isSuperseded(Map<String, Object> metadata) {
        return metadata != null && SUPERSEDED.equals(String.valueOf(metadata.get(VALIDITY)));
    }

    static boolean isDraft(Map<String, Object> metadata) {
        return metadata != null && DRAFT.equals(String.valueOf(metadata.get(VALIDITY)));
    }

    /** Tells the model, inside the evidence, that this text is no longer valid. */
    static String mark(String text, Object revision) {
        String number = revision == null || revision.toString().isBlank() ? "" : "، ویرایش " + revision;
        return MARK + number + " — اکنون معتبر نیست]\n" + text;
    }

    /** Extra rule for evidence that contains a superseded passage. Empty for ordinary evidence. */
    static String instructions(String evidence) {
        return evidence == null || !evidence.contains(MARK) ? "" : "\n- Passages that begin with \"" + MARK
                + "\" come from a superseded revision. State clearly in the answer that this content is no longer valid, "
                + "and never present it as the current rule.";
    }

    private static String normalize(String text) {
        return RagLookup.fold(text == null ? "" : text).replace('\u200C', ' ').replaceAll("\\s+", " ").strip();
    }
}
