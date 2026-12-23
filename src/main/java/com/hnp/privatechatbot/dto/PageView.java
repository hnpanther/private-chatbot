package com.hnp.privatechatbot.dto;

import com.hnp.privatechatbot.util.TextSearch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a searchable admin list, rendered by {@code fragments/pager}.
 *
 * @param rows       rows of this page
 * @param query      search text to show again in the search box
 * @param page       zero-based page number, already moved inside the available range
 * @param totalPages number of pages, zero when nothing matches
 * @param total      number of matching rows on all pages
 * @param offset     number of matching rows before this page, used for row numbers
 */
public record PageView<T>(List<T> rows, String query, int page, int totalPages, long total, long offset) {

    /** Rows on one page of every admin list that uses this type. */
    public static final int SIZE = 25;

    /**
     * Loads one page from the database. A page past the end becomes the last page, which happens after
     * the last row of a page is deleted or when the search text narrows the list.
     */
    public static <T> PageView<T> load(String query, int page, Function<Pageable, Page<T>> source) {
        int current = Math.max(page, 0);
        Page<T> found = source.apply(PageRequest.of(current, SIZE));
        if (found.getTotalPages() > 0 && current >= found.getTotalPages()) {
            current = found.getTotalPages() - 1;
            found = source.apply(PageRequest.of(current, SIZE));
        } else if (found.getTotalPages() == 0) {
            current = 0;
        }
        return new PageView<>(found.getContent(), TextSearch.clean(query), current, found.getTotalPages(),
                found.getTotalElements(), (long) current * SIZE);
    }

    /** Searches and pages a short list that is needed in memory anyway, such as departments. */
    public static <T> PageView<T> of(List<T> all, String query, int page, Function<T, String> text) {
        List<T> matching = all.stream().filter(row -> TextSearch.matches(query, text.apply(row))).toList();
        int pages = (matching.size() + SIZE - 1) / SIZE;
        int current = Math.clamp(page, 0, Math.max(pages - 1, 0));
        int from = current * SIZE;
        return new PageView<>(matching.subList(from, Math.min(from + SIZE, matching.size())),
                TextSearch.clean(query), current, pages, matching.size(), from);
    }
}
