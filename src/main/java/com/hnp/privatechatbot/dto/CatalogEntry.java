package com.hnp.privatechatbot.dto;

import java.util.List;

/** Compact catalog projection, including the original citation and evidence quality.
 *
 * @param type  main type, which groups the files of one logical document
 * @param types all types of the document, including the main one
 * @param superseded a newer revision replaced this file, or an administrator marked it as obsolete
 */
public record CatalogEntry(long id, String filename, int chunks, String type, String number, String key,
                           String title, String subject, String revision, String summary, String keywords,
                           String attributes, int confidence, boolean verified, String location,
                           List<String> types, boolean superseded) {

    /** A document whose revision is valid. */
    public CatalogEntry(long id, String filename, int chunks, String type, String number, String key,
                        String title, String subject, String revision, String summary, String keywords,
                        String attributes, int confidence, boolean verified, String location, List<String> types) {
        this(id, filename, chunks, type, number, key, title, subject, revision, summary, keywords, attributes,
                confidence, verified, location, types, false);
    }

    /** Numeric revision for comparisons, so 10 is newer than 9. A revision without a leading number gives -1. */
    public int revisionNumber() {
        return revisionNumber(revision);
    }

    /** Accepts Persian digits and a prefix such as "Rev". */
    public static int revisionNumber(String revision) {
        if (revision == null) return -1;
        var match = REVISION.matcher(revision.strip());
        return match.matches() ? Integer.parseInt(match.group(1)) : -1;
    }

    /** A document with one type, as the automatic extraction creates it. */
    public CatalogEntry(long id, String filename, int chunks, String type, String number, String key,
                        String title, String subject, String revision, String summary, String keywords,
                        String attributes, int confidence, boolean verified, String location) {
        this(id, filename, chunks, type, number, key, title, subject, revision, summary, keywords, attributes,
                confidence, verified, location, List.of(type));
    }

    private static final java.util.regex.Pattern REVISION =
            java.util.regex.Pattern.compile("(?i)(?:rev(?:ision)?|r|v)?[ ._-]*(\\p{Nd}{1,4})(?!\\p{Nd}).*");

    /** Unnumbered files must never collapse into a single group. */
    public String group() {
        return group("");
    }

    /** A question about one type groups by that type, even when it is not the main type of every file. */
    public String group(String asked) {
        return (asked.isBlank() ? type : asked) + "/" + (key.isBlank() ? "#" + id : key);
    }
}
