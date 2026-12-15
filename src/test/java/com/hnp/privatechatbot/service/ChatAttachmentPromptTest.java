package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The model sees extracted file text. The chat bubble does not. */
class ChatAttachmentPromptTest {

    @Test
    void renderForModel_includesReadyTextAndSkipsFailures() {
        ChatAttachment ready = file("people.xlsx", AttachmentState.READY, "علی\nمریم");
        ChatAttachment failed = file("broken.pdf", AttachmentState.FAILED, "secret");

        String prompt = ChatAttachmentService.renderForModel(List.of(ready, failed), 20_000);

        assertThat(prompt).contains("[file: people.xlsx]").contains("علی").contains("مریم");
        assertThat(prompt).doesNotContain("broken.pdf").doesNotContain("secret");
        assertThat(ChatService.modelMessage("چند نفر؟", prompt)).contains("User question:\nچند نفر؟");
    }

    @Test
    void fitExtract_dropsNumericCellsWhenTheSheetExceedsTheWindow() {
        String row = "فعال 4928 ابراهیم صادقی 09171688703 5379731910\n";
        String sheet = "[file: people.xlsx]\n" + row.repeat(4_000);

        String fitted = ChatAttachmentService.fitExtract(sheet, "چند آقا و چند خانم؟", 64_000);

        assertThat(fitted).contains("ابراهیم صادقی").contains("Numeric cells were omitted");
        assertThat(fitted).doesNotContain("09171688703");
        assertThat(fitted.length()).isLessThan(sheet.length());
    }

    @Test
    void fitExtract_keepsComputedTableCounts() {
        String profile = """
                آمار جدول
                تعداد ردیف داده: 3948
                شمارش «وضعیت»: فعال=3940؛ مرخصی پزشکی=8

                فعال نام
                """ + "x".repeat(200_000);

        String fitted = ChatAttachmentService.fitExtract(profile, "چند آقا؟", 64_000);
        assertThat(fitted).contains("تعداد ردیف داده: 3948").contains("3940");
    }

    @Test
    void fitExtract_keepsNumbersWhenTheQuestionContainsOne() {
        String sheet = "علی 09120000000\n".repeat(8_000);

        String fitted = ChatAttachmentService.fitExtract(sheet, "شماره 09120000000 مال کیست؟", 64_000);

        assertThat(fitted).contains("09120000000");
    }

    @Test
    void renderForModel_truncatesPastTheBudget() {
        ChatAttachment ready = file("sheet.csv", AttachmentState.READY, "x".repeat(5_000));

        String prompt = ChatAttachmentService.renderForModel(List.of(ready), 1_200);

        assertThat(prompt).contains("[truncated]");
        assertThat(prompt.length()).isLessThan(1_400);
    }

    private static ChatAttachment file(String name, AttachmentState state, String text) {
        ChatAttachment row = new ChatAttachment();
        row.setDisplayName(name);
        row.setState(state);
        row.setExtractedText(text);
        return row;
    }
}
