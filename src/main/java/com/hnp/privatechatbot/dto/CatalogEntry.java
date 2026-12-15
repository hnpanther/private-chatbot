package com.hnp.privatechatbot.dto;

/** Compact catalog projection, including the original citation and evidence quality. */
public record CatalogEntry(long id, String filename, int chunks, String type, String number, String key,
                           String title, String subject, String revision, String summary, String keywords,
                           String attributes, int confidence, boolean verified, String location) {
    /** Unnumbered files must never collapse into a single group. */
    public String group() {
        return type + "/" + (key.isBlank() ? "#" + id : key);
    }
}
