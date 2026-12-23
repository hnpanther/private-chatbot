package com.hnp.privatechatbot.dto;

import java.util.List;

/** Compact catalog projection, including the original citation and evidence quality.
 *
 * @param type  main type, which groups the files of one logical document
 * @param types all types of the document, including the main one
 */
public record CatalogEntry(long id, String filename, int chunks, String type, String number, String key,
                           String title, String subject, String revision, String summary, String keywords,
                           String attributes, int confidence, boolean verified, String location,
                           List<String> types) {

    /** A document with one type, as the automatic extraction creates it. */
    public CatalogEntry(long id, String filename, int chunks, String type, String number, String key,
                        String title, String subject, String revision, String summary, String keywords,
                        String attributes, int confidence, boolean verified, String location) {
        this(id, filename, chunks, type, number, key, title, subject, revision, summary, keywords, attributes,
                confidence, verified, location, List.of(type));
    }

    /** Unnumbered files must never collapse into a single group. */
    public String group() {
        return group("");
    }

    /** A question about one type groups by that type, even when it is not the main type of every file. */
    public String group(String asked) {
        return (asked.isBlank() ? type : asked) + "/" + (key.isBlank() ? "#" + id : key);
    }
}
