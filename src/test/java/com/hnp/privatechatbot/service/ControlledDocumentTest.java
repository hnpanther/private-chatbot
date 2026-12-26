package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.CatalogEntry;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.repository.RagTextRepository;
import com.hnp.privatechatbot.util.ControlledDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Codes, revisions and questions about controlled management system documents. */
class ControlledDocumentTest {

    private static CatalogEntry extract(String filename, String body) {
        return CatalogExtractor.extract(1, filename, 3, List.of(new Document(body, Map.of("page", 1))));
    }

    @ParameterizedTest
    @CsvSource({
            "IMS-PR-005-R2.docx, IMS-PR-005, 2, IMS_PROCEDURE",
            "IMS-PR-005 روش اجرایی کنترل تجهیزات Rev03.pdf, IMS-PR-005, 03, IMS_PROCEDURE",
            "HSE-WI-12 ویرایش ۴.docx, HSE-WI-12, 4, WORK_INSTRUCTION",
            "IMS_FR_007_Rev.1.xlsx, IMS-FR-007, 1, FORM",
            "نظام‌نامه کیفیت QA-MA-01 بازنگری 6.pdf, QA-MA-01, 6, MANUAL",
            "روش اجرایی مدیریت قراردادها.docx, '', '', IMS_PROCEDURE",
            "دستورالعمل کاری جوشکاری.docx, '', '', WORK_INSTRUCTION",
            "دستورالعمل خرید.docx, '', '', PROCEDURE",
            "TE-03015-Rev00.pdf, TE-03015, 00, TENDER",
            "قرارداد فرم اجاره.pdf, '', '', CONTRACT",
            "report 2024.pdf, '', '', OTHER"})
    void readsTheIdentityFromTheFileName(String filename, String number, String revision, String type) {
        var entry = extract(filename, "متن");
        assertThat(entry.number()).isEqualTo(number);
        assertThat(entry.revision()).isEqualTo(revision);
        assertThat(entry.type()).isEqualTo(type);
    }

    @Test
    void readsLabelsOfTheCoverButNotTemplateCodesOfTenders() {
        var procedure = extract("scan.pdf", "روش اجرایی خرید\nکد مدرک: IMS/PR/011\nشماره بازنگری: ۳");
        assertThat(procedure.number()).isEqualTo("IMS/PR/011");
        assertThat(procedure.key()).isEqualTo("imspr011");
        assertThat(procedure.revisionNumber()).isEqualTo(3);
        assertThat(extract("مناقصه خرید.pdf", "مناقصه\nکد مدرک: IMS-FR-011").number()).isEmpty();
    }

    @Test
    void revisionsAreComparedAsNumbers() {
        assertThat(CatalogEntry.revisionNumber("10")).isGreaterThan(CatalogEntry.revisionNumber("۹"));
        assertThat(CatalogEntry.revisionNumber("Rev. 02")).isEqualTo(2);
        assertThat(CatalogEntry.revisionNumber("A")).isEqualTo(-1);
        assertThat(CatalogEntry.revisionNumber("")).isEqualTo(-1);
        assertThat(CatalogEntry.revisionNumber("14031205")).isEqualTo(-1);
    }

    @Test
    void recognizesQuestionsAboutRevisions() {
        assertThat(DocumentHistory.of("سقف خرید در ویرایش قبلی چقدر بود؟").previous()).isTrue();
        assertThat(DocumentHistory.of("ویرایش‌های قدیمی").asked()).isTrue();
        assertThat(DocumentHistory.of("تفاوت ویرایش ۲ و ۳ روش اجرایی خرید").revisions()).containsExactlyInAnyOrder(2, 3);
        assertThat(DocumentHistory.of("IMS-PR-005-R2").revisions()).containsExactly(2);
        assertThat(DocumentHistory.of("فهرست اسناد منسوخ").obsolete()).isTrue();
        for (String q : List.of("سقف خرید چقدر است؟", "سؤال قبلی را کامل کن", "گزارش سال قبل", "revenue 2024", "ویرایش 1403")) {
            assertThat(DocumentHistory.of(q).asked()).as(q).isFalse();
        }
    }

    @Test
    void fullCodesAreParsedAsOneNumber() {
        assertThat(CatalogQuery.parse("IMS-PR-005 چیه").keys()).containsExactly("imspr005");
        assertThat(CatalogQuery.parse("الزامات ویرایش ۲ از IMS-PR-005 چیست؟").keys()).containsExactly("imspr005");
        assertThat(CatalogQuery.parse("تفاوت ویرایش ۱۱ و ۱۲ سند IMS-PR-005").keys()).containsExactly("imspr005");
        assertThat(CatalogQuery.parse("مقایسه IMS-PR-005 و HSE-WI-12").keys()).containsExactly("imspr005", "hsewi12");
        assertThat(CatalogQuery.parse("کد ab-1234 چیست").keys()).containsExactly("ab1234");
    }

    @Test
    void followUpsKeepTheDocumentCode() {
        var history = List.of(user("شرایط IMS-PR-005 چیست؟"));
        assertThat(CatalogQuery.resolveReference("در ویرایش قبلی چطور بود؟", history)).startsWith("ims-pr-005 ");
        assertThat(CatalogQuery.resolveReference("این روش اجرایی را خلاصه کن", history)).startsWith("ims-pr-005 ");
        assertThat(CatalogQuery.resolveReference("سقف مرخصی چند روز است؟", history)).isEqualTo("سقف مرخصی چند روز است؟");
        assertThat(CatalogQuery.resolveReference("این سند چیست", List.of(user("شرایط IMS-PR-005 چیست؟"), user("هوا چطور است؟"))))
                .isEqualTo("این سند چیست");
    }

    private static ChatMessage user(String text) {
        ChatMessage message = new ChatMessage();
        message.setRole(ChatMessage.Role.USER);
        message.setContent(text);
        return message;
    }

    // ── Catalog answers ───────────────────────────────────────────────────────

    private final DocumentCatalogService catalog = mock(DocumentCatalogService.class);
    private final RagTextRepository text = mock(RagTextRepository.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final CatalogRetrieval router = new CatalogRetrieval(catalog, text);

    private static CatalogEntry revision(long id, String revision, boolean superseded) {
        return new CatalogEntry(id, "IMS-PR-005-R" + revision + ".docx", 4, "IMS_PROCEDURE", "IMS-PR-005", "imspr005", "t" + id,
                "خرید کالا", revision, "", "", "{}", 95, false, "صفحه 1", List.of("IMS_PROCEDURE"), superseded);
    }

    private LlmService.RagRetrievalResult ask(String question, CatalogEntry... files) {
        Map<String, String> types = new LinkedHashMap<>(CatalogExtractor.TYPES);
        types.putAll(ControlledDocument.NAMES);
        when(catalog.types()).thenReturn(types);
        when(catalog.visible(anyLong(), anyString(), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(List.of(files));
        when(catalog.visible(anyLong(), anyString(), any()))
                .thenReturn(java.util.Arrays.stream(files).filter(f -> !f.superseded()).toList());
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                passage(2, "سقف خرید ۵۰ میلیون"), passage(3, "سقف خرید ۸۰ میلیون")));
        return router.route(2, question, vectors, 5, .6);
    }

    private static Document passage(long id, String body) {
        return Document.builder().id("p" + id).text(body).metadata(Map.of("document_id", id, "page", 2)).score(.9).build();
    }

    @Test
    void onlyTheValidRevisionAnswersAnOrdinaryQuestion() {
        var result = ask("سقف خرید در IMS-PR-005 چقدر است؟", revision(2, "2", true), revision(3, "3", false));
        assertThat(result.contextText()).contains("۸۰ میلیون").doesNotContain("۵۰ میلیون", "منسوخ");
    }

    @Test
    void earlierRevisionsAreLabelledAndComparisonsKeepBoth() {
        CatalogEntry[] files = {revision(1, "1", true), revision(2, "2", true), revision(3, "3", false)};
        for (String q : List.of("سقف خرید در ویرایش قبلی IMS-PR-005 چقدر بود؟", "سقف خرید در ویرایش ۲ IMS-PR-005 چقدر بود؟")) {
            var past = ask(q, files);
            assertThat(past.contextText()).as(q).contains("نسخهٔ منسوخ، ویرایش 2", "۵۰ میلیون").doesNotContain("۸۰ میلیون");
            assertThat(past.withoutSources().contextText()).contains("نسخهٔ منسوخ، ویرایش 2").doesNotContain("docx");
        }
        assertThat(ask("سقف خرید در ویرایش قبلی و جدید IMS-PR-005 چه تفاوتی دارد؟", files).contextText())
                .contains("۵۰ میلیون", "۸۰ میلیون");
    }

    @Test
    void aDocumentWithoutValidRevisionSaysSo() {
        assertThat(ask("سقف خرید در IMS-PR-005 چقدر است؟", revision(2, "2", true)).directAnswer()).contains("منسوخ شده است");
    }

    @Test
    void aLooselyNamedTypeStillFindsTheCode() {
        var procedure = revision(3, "3", false);
        Map<String, String> types = new LinkedHashMap<>(CatalogExtractor.TYPES);
        types.putAll(ControlledDocument.NAMES);
        when(catalog.types()).thenReturn(types);
        // The file is a procedure, and the question calls it an instruction.
        when(catalog.visible(anyLong(), org.mockito.ArgumentMatchers.eq(""), any())).thenReturn(List.of(procedure));
        assertThat(router.route(2, "موضوع دستورالعمل IMS-PR-005 چیست", vectors, 5, .6).directAnswer()).contains("خرید کالا");
    }
}
