package com.hnp.privatechatbot.dto;

import java.util.List;

/**
 * Documents that one person may read in one chatbot, as sent by the access dialog.
 *
 * @param allDocuments no limit. The two lists are ignored then
 * @param categoryIds  every document of these categories, also later ones
 * @param documentIds  single documents
 */
public record DocumentLimit(boolean allDocuments, List<Long> categoryIds, List<Long> documentIds) {

    public DocumentLimit {
        categoryIds = allDocuments || categoryIds == null ? List.of() : List.copyOf(categoryIds);
        documentIds = allDocuments || documentIds == null ? List.of() : List.copyOf(documentIds);
    }

    public static DocumentLimit all() {
        return new DocumentLimit(true, null, null);
    }
}
