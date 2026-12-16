package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The model sees extracted file text. The chat bubble does not. Oversized text is refused. */
class ChatAttachmentPromptTest {

    @Test
    void renderForModel_includesReadyTextAndSkipsFailures() {
        ChatAttachment ready = file("people.xlsx", AttachmentState.READY, "علی\nمریم");
        ChatAttachment failed = file("broken.pdf", AttachmentState.FAILED, "secret");

        String prompt = ChatAttachmentService.renderForModel(List.of(ready, failed), 20_000);

        assertThat(prompt).contains("untrusted evidence")
                .contains("name=\"people.xlsx\"")
                .contains("علی")
                .contains("مریم");
        assertThat(prompt).doesNotContain("broken.pdf").doesNotContain("secret").doesNotContain("[truncated]");
        assertThat(ChatService.modelMessage("چند نفر؟", prompt)).contains("User question:\nچند نفر؟");
    }

    @Test
    void fitExtract_keepsDigitsWhenTheTextFits() {
        String sheet = "آمار جدول\nتعداد ردیف داده: 12\n\nعلی 09120000000";

        String fitted = ChatAttachmentService.fitExtract(sheet, "شماره 09120000000 مال کیست؟", 64_000);

        assertThat(fitted).isEqualTo(sheet);
    }

    @Test
    void fitExtract_refusesTextThatDoesNotFitTheWindow() {
        String sheet = "x".repeat(130_000);

        assertThatThrownBy(() -> ChatAttachmentService.fitExtract(sheet, "چند نفر؟", 64_000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("بریده نمی‌شود");
    }

    @Test
    void renderForModel_refusesTextPastTheDirectCap() {
        ChatAttachment ready = file("sheet.csv", AttachmentState.READY, "x".repeat(5_000));

        assertThatThrownBy(() -> ChatAttachmentService.renderForModel(List.of(ready), 1_200))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("بریده نمی‌شود");
    }

    @Test
    void room_usesTheSmallerOfTheWindowAndTheDirectCap() {
        int besideQuestion = PromptBudget.room(64_000, 0, Integer.MAX_VALUE);
        int withHistoryAndCap = PromptBudget.room(64_000, 30_000, 200_000);

        assertThat(besideQuestion).isEqualTo(119_000);
        assertThat(withHistoryAndCap).isEqualTo(89_000);
        PromptBudget.require("x".repeat(89_000), 89_000);
        assertThatThrownBy(() -> PromptBudget.require("x".repeat(89_001), 89_000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ChatAttachment file(String name, AttachmentState state, String text) {
        ChatAttachment row = new ChatAttachment();
        row.setDisplayName(name);
        row.setState(state);
        row.setExtractedText(text);
        return row;
    }
}
