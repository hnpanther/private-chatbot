package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.service.LlmService.RagRetrievalResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A chatbot that answers only from documents never reaches the model without evidence. */
class DocumentsOnlyPolicyTest {

    private final ChatBot bot = new ChatBot();

    @BeforeEach
    void setUp() {
        bot.setName("دستیار IMS");
        bot.setDocumentsOnly(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"سلام", "سلام!", "سلام، خسته نباشید", "Hello", "تو کی هستی؟", "سلام چه کمکی می‌توانی بکنی؟", "چه کاری میتونی انجام بدی"})
    void greetingsReceiveAWelcomeThatNamesTheAssistant(String message) {
        assertThat(DocumentsOnlyPolicy.smallTalk(bot, message).directAnswer()).contains("دستیار IMS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ممنون", "خیلی ممنون از شما", "thanks", "خداحافظ"})
    void thanksReceiveAShortReply(String message) {
        assertThat(DocumentsOnlyPolicy.smallTalk(bot, message).directAnswer()).isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings = {"سلام، سقف مرخصی چند روز است؟", "پایتخت فرانسه کجاست؟", "راهنمای خرید چیست؟", "خلاصه‌تر بگو", "؟"})
    void questionsAreNeverSmallTalk(String message) {
        assertThat(DocumentsOnlyPolicy.smallTalk(bot, message)).isNull();
    }

    @Test
    void missingEvidenceIsReplacedByTheConfiguredMessage() {
        assertThat(DocumentsOnlyPolicy.enforce(bot, RagRetrievalResult.notFound(), false).directAnswer())
                .isEqualTo(DocumentsOnlyPolicy.DEFAULT_NO_ANSWER);
        bot.setNoAnswerMessage("با واحد IMS تماس بگیرید.");
        assertThat(DocumentsOnlyPolicy.enforce(bot, RagRetrievalResult.empty(), false).directAnswer())
                .isEqualTo("با واحد IMS تماس بگیرید.");
        assertThat(DocumentsOnlyPolicy.enforce(bot, null, false).directAnswer()).isEqualTo("با واحد IMS تماس بگیرید.");
    }

    @Test
    void documentsReportsAndOwnFilesCountAsEvidence() {
        var document = new RagRetrievalResult("[منبع: a.pdf]\nمتن", List.of());
        var report = RagRetrievalResult.report("rows", List.of(), "جمع: ۱۰");
        assertThat(DocumentsOnlyPolicy.enforce(bot, document, false)).isSameAs(document);
        assertThat(DocumentsOnlyPolicy.enforce(bot, report, false)).isSameAs(report);
        assertThat(DocumentsOnlyPolicy.enforce(bot, RagRetrievalResult.notFound(), true).directAnswer()).isNull();
    }

    @Test
    void theSwitchIsOffByDefaultAndChangesNothing() {
        bot.setDocumentsOnly(false);
        var none = RagRetrievalResult.notFound();
        assertThat(DocumentsOnlyPolicy.enforce(bot, none, false)).isSameAs(none);
        assertThat(DocumentsOnlyPolicy.smallTalk(bot, "سلام")).isNull();
        assertThat(new ChatBot().isDocumentsOnly()).isFalse();
    }

    @Test
    void savingKeepsTheDocumentSearchOnAndLimitsTheMessage() {
        bot.setRagEnabled(false);
        bot.setNoAnswerMessage("   ");
        DocumentsOnlyPolicy.normalize(bot);
        assertThat(bot.isRagEnabled()).isTrue();
        assertThat(bot.getNoAnswerMessage()).isNull();
        bot.setNoAnswerMessage("x".repeat(501));
        assertThatThrownBy(() -> DocumentsOnlyPolicy.normalize(bot)).isInstanceOf(IllegalArgumentException.class);
    }
}
