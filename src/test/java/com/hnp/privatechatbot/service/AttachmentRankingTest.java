package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.RagCitationDto;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Private ranking never sees another owner's passages. The caller has already filtered them. */
class AttachmentRankingTest {

    @Test
    void exactPhoneStaysInsideTheMatchingFile() {
        var north = passage("c1", "a", "people.xlsx", "09120000000 علی");
        var south = passage("c2", "b", "people.xlsx", "09121111111 مریم");

        var selection = AttachmentRanking.select(List.of(north, south), List.of("a", "b"),
                "شماره 09120000000 مال کیست؟", "شماره 09120000000 مال کیست؟",
                Map.of("c2", 0.99), 5, 20_000, 8, 0.60);

        assertThat(selection.evidence()).contains("علی").doesNotContain("مریم");
        assertThat(selection.citations()).extracting(RagCitationDto::attachmentId).containsExactly("a");
        assertThat(selection.citations().getFirst().methods()).contains(RagCitationDto.Method.EXACT);
        assertThat(selection.citations().getFirst().semanticScore()).isNull();
    }

    @Test
    void comparisonKeepsAPassageFromEachFile() {
        var north = passage("c1", "a", "north.xlsx", "فروش شمال بالا رفت");
        var south = passage("c2", "b", "south.xlsx", "فروش جنوب پایین آمد");

        var selection = AttachmentRanking.select(List.of(north, south), List.of("a", "b"),
                "فروش شمال و جنوب را مقایسه کن", "فروش شمال و جنوب را مقایسه کن",
                Map.of(), 5, 20_000, 8, 0.60);

        assertThat(selection.evidence()).contains("شمال").contains("جنوب");
        assertThat(selection.citations()).extracting(RagCitationDto::attachmentId).containsExactlyInAnyOrder("a", "b");
        assertThat(selection.coverage()).contains("کامل");
    }

    @Test
    void summaryNamesSectionsThatExceedTheBatchCap() {
        var passages = List.of(
                passage("c1", "a", "book.pdf", "x".repeat(100)),
                passage("c2", "a", "book.pdf", "y".repeat(100)),
                passage("c3", "a", "book.pdf", "z".repeat(100)));
        passages.get(1).index();

        var selection = AttachmentRanking.select(passages, List.of("a"),
                "کل فایل را خلاصه کن", "کل فایل را خلاصه کن", Map.of(), 5, 180, 1, 0.60);

        assertThat(selection.batches()).hasSize(1);
        assertThat(selection.coverage()).contains("خلاصه نشد");
    }

    @Test
    void weakSemanticScoreDoesNotBecomeEvidence() {
        var passage = passage("c1", "a", "note.txt", "قرارداد خرید سالانه");

        var selection = AttachmentRanking.select(List.of(passage), List.of("a"),
                "موضوع دیگری", "موضوع دیگری", Map.of("c1", 0.2), 5, 20_000, 8, 0.60);

        assertThat(selection.directAnswer()).contains("پیدا نشد");
        assertThat(selection.evidence()).isBlank();
    }

    private static AttachmentRanking.Passage passage(String id, String file, String name, String text) {
        int index = id.charAt(1) - '1';
        return new AttachmentRanking.Passage(id, file, name, "abc123", index, "بخش " + (index + 1), text);
    }
}
