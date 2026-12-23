package com.hnp.privatechatbot.util;

import com.hnp.privatechatbot.dto.PageView;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Text folding and in-memory paging of the admin lists. */
class TextSearchTest {

    @Test
    void foldsKeyboardVariantsAndMatchesEveryWordInAnyOrder() {
        assertThat(TextSearch.matches("علي ۱۲", "گزارش 12 علی")).isTrue();
        assertThat(TextSearch.matches("شركت می شود", "می‌شود شرکت")).isTrue();
        assertThat(TextSearch.matches("REPORT", "report_2024.pdf")).isTrue();
        assertThat(TextSearch.matches("report سعید", "report_2024.pdf")).isFalse();
        assertThat(TextSearch.matches("  ", "anything")).isTrue();
        assertThat(TextSearch.clean("x".repeat(500))).hasSize(TextSearch.MAX_LENGTH);
    }

    @Test
    void movesAPageOutsideTheRangeToTheNearestPage() {
        List<Integer> all = IntStream.range(0, 60).boxed().toList();
        assertThat(PageView.of(all, "", 1, String::valueOf).rows()).startsWith(25).hasSize(25);
        PageView<Integer> last = PageView.of(all, "", 99, String::valueOf);
        assertThat(last.page()).isEqualTo(2);
        assertThat(last.rows()).hasSize(10);
        assertThat(last.offset()).isEqualTo(50);
        assertThat(PageView.of(all, "nothing", -4, String::valueOf)).satisfies(empty -> {
            assertThat(empty.rows()).isEmpty();
            assertThat(empty.page()).isZero();
        });
    }
}
