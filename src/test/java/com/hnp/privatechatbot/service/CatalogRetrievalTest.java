package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.*;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.RagTextRepository;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static com.hnp.privatechatbot.dto.RagCitationDto.Method.*;

/** Persian routing, evidence fidelity and fail-closed document selection. */
class CatalogRetrievalTest {
    private final DocumentCatalogService catalog = mock(DocumentCatalogService.class);
    private final RagTextRepository text = mock(RagTextRepository.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final CatalogRetrieval router = new CatalogRetrieval(catalog, text);

    @org.junit.jupiter.api.BeforeEach
    void builtInTypes() {
        when(catalog.types()).thenReturn(CatalogExtractor.TYPES);
    }

    private CatalogEntry file(long id, String filename, String body) {
        return CatalogExtractor.extract(id, filename, 100, List.of(new Document(body, Map.of("page", 1))));
    }

    private LlmService.RagRetrievalResult ask(String question) {
        when(catalog.visible(eq(2L), eq("TENDER"), anyList())).thenReturn(List.of(
                file(1, "TE-03015-Rev00.pdf", "تکمیل ساختمان\nTE-03015"),
                file(2, "TE-03042.pdf", "TE-Product-LEC-30420شماره مناقصه"),
                file(3, "TE-03042-PQ.docx", "موضوع مناقصه: خرید تجهیزات کد مدرک: X")));
        return router.route(2, question, vectors, 5, 0.6);
    }

    @Test
    void inventoryUsesLogicalNumbersAndBestCoverWithoutInference() {
        for (String q : List.of("لیست مناقصات رو بده", "شماره مناقصات رو بده", "فهرست مناقصه‌ها با موضوع")) {
            var result = ask(q);
            assertThat(result.directAnswer()).contains("2 مناقصه در 3 فایل", "TE-03015 — تکمیل ساختمان",
                    "TE-03042 — خرید تجهیزات").doesNotContain("30420");
            assertThat(result.citations()).hasSize(3);
            assertThat(result.citations().getFirst().diagnostics().modelUsed()).isFalse();
        }
        assertThat(ask("چند مناقصه داریم؟").directAnswer()).isEqualTo("2 مناقصه در 3 فایل");
        verifyNoInteractions(text, vectors);
    }

    @Test
    void identifiersAreExactAndPreserveDisplayDigits() {
        for (String q : List.of("مناقصه 3015 مربوط به چیه", "مناقصه شماره ۰۳۰۱۵", "TE03015", "te-٣٠١٥")) {
            assertThat(ask(q).directAnswer()).contains("TE-03015").doesNotContain("3042");
        }
        assertThat(ask("مناقصه 301 چیه").citations()).isEmpty();
        assertThat(ask("مناقصه 3015 و 8888 رو مقایسه کن").citations()).isEmpty();
        verifyNoInteractions(text, vectors);
    }

    @Test
    void visualOrderRepairRequiresMatchingEvidence() {
        String header = "TE-Product-LEC-30420شماره مناقصه";
        assertThat(CatalogExtractor.repairHeader("TE-03042.pdf", header)).startsWith("TE-03042 ");
        assertThat(CatalogExtractor.repairHeader("TE-03015.pdf", header)).isEqualTo(header);
        assertThat(CatalogExtractor.repairHeader("TE-03042.pdf", "TE-30420")).isEqualTo("TE-30420");
    }

    @Test
    void scopedSearchChecksBackendResultsAndMergesEvidence() {
        Document good = passage(1, "مبلغ تضمین", .86);
        when(text.scoped(eq(List.of(1L)), anyList(), anyInt())).thenReturn(List.of(good));
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                passage(2, "unauthorized", .99), passage(1, "irrelevant", .21), good));
        var result = ask("مبلغ تضمین مناقصه 3015 چقدره؟");
        verify(vectors).similaritySearch(argThat((SearchRequest request) -> request.getFilterExpression() != null));
        assertThat(result.directAnswer()).isNull();
        assertThat(result.contextText()).contains("مبلغ تضمین").doesNotContain("unauthorized", "irrelevant", "03042");
        assertThat(result.citations()).hasSize(2);
        assertThat(result.citations().getLast().methods()).containsExactlyInAnyOrder(SEMANTIC, KEYWORD);
        assertThat(result.citations().getLast().semanticScore()).isEqualTo(.86);
    }

    private Document passage(long id, String text, double score) {
        return Document.builder().text(text).metadata("document_id", id).score(score).build();
    }

    @Test
    void strongParaphrasesCanCompeteWithRepeatedKeywordHits() {
        var repeated = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> passage(1, "مبلغ تضمین " + i, .6)).toList();
        when(text.scoped(eq(List.of(1L)), anyList(), anyInt())).thenReturn(repeated);
        when(vectors.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(passage(1, "ارزش ضمانت‌نامه", .99)));
        var result = ask("مبلغ تضمین مناقصه 3015 چقدره؟");
        assertThat(result.contextText()).contains("ارزش ضمانت‌نامه", "مبلغ تضمین");
        assertThat(result.citations().getFirst().diagnostics().selectedChunks()).isEqualTo(5);
    }

    @Test
    void comparisonIncludesEachGroupAndSurvivesVectorFailure() {
        when(vectors.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException());
        when(text.scoped(eq(List.of(1L)), anyList(), anyInt())).thenReturn(List.of(passage(1,"تضمین اول",.7)));
        when(text.scoped(eq(List.of(2L,3L)), anyList(), anyInt())).thenReturn(List.of(passage(3,"تضمین دوم",.8)));
        assertThat(ask("تضمین مناقصه 3015 و 3042 رو مقایسه کن").contextText()).contains("تضمین اول", "تضمین دوم");
        assertThat(ask("مناقصه 3015 و 3042 رو مقایسه کن").directAnswer()).contains("TE-03015", "TE-03042");
    }

    @Test
    void ordinaryQuestionsAndDirectoryLookupsBypassCatalog() {
        for (String q : List.of("شماره ۹۱۲۰۰۰۰۰۰۰ مال کیه؟", "نصب باسکول", "شرایط مناقصه چیست؟", "لیست برنامه ها")) {
            assertThat(router.route(2, q, vectors, 5, .6)).isNull();
        }
        verify(catalog, never()).visible(anyLong(), anyString(), anyList());
        verifyNoInteractions(text, vectors);
    }

    @Test
    void diagnosticsSurvivePersistenceButAreAdminOnly() {
        var citations = RagCitationDto.fromJson(RagCitationDto.toJson(ask("لیست مناقصات").citations()));
        User viewer = mock(User.class);
        assertThat(ChatService.visibleCitations(viewer, citations)).isEmpty();
        when(viewer.hasPermission(any())).thenReturn(true);
        assertThat(ChatService.visibleCitations(viewer, citations).getFirst().diagnostics()).isNull();
        when(viewer.hasRole("ROLE_ADMIN")).thenReturn(true);
        assertThat(ChatService.visibleCitations(viewer, citations).getFirst().diagnostics().matchedGroups()).isEqualTo(2);
    }

    @Test
    void enrichmentRequiresVerbatimEvidenceAndCannotChangeTheIdentifier() {
        var row = file(1, "TE-03015.pdf", "متن");
        var cover = List.of(new Document("خرید تجهیزات", Map.of("page", 3)));
        assertThat(new CatalogEnricher("").enrich(row, cover)).isSameAs(row);
        assertThat(CatalogEnricher.acceptQuote(row, cover, "اطلاعات ساختگی")).isSameAs(row);
        var enriched = CatalogEnricher.acceptQuote(row, cover, "خرید تجهیزات");
        assertThat(enriched.number()).isEqualTo("TE-03015");
        assertThat(enriched.location()).isEqualTo("صفحه 3");
        assertThat(enriched.verified()).isFalse();
    }

    @Test
    void referencesUseOnlyTheLastExplicitUserSelection() {
        var prior = new com.hnp.privatechatbot.entity.ChatMessage();
        prior.setRole(com.hnp.privatechatbot.entity.ChatMessage.Role.USER);
        prior.setContent("مناقصه ۳۰۱۵ چیه");
        var history = List.of(prior);
        String query = CatalogQuery.resolveReference("مبلغ تضمینش چقدره؟", history);
        assertThat(CatalogQuery.parse(query).keys()).containsExactly("3015");
        assertThat(CatalogQuery.resolveReference("مناقصه 3042 چیه", history)).isEqualTo("مناقصه 3042 چیه");
        prior.setContent("لیست مناقصات");
        assertThat(CatalogQuery.resolveReference("مبلغش چقدره؟", history)).isEqualTo("مبلغش چقدره؟");
    }

    @Test
    void attachmentsKeepModelGenerationEnabled() {
        var catalogResult = ask("مناقصه 3015 چیه");
        var result = LlmService.RagRetrievalResult.withFiles(catalogResult, "attached text");
        assertThat(result.directAnswer()).isNull();
        assertThat(result.contextText()).contains("TE-03015");
        assertThat(result.citations().getFirst().diagnostics().modelUsed()).isTrue();
    }

    /** A title comes from the file name, so users without the source permission see it only after verification. */
    @Test
    void titlesAreHiddenFromUsersWithoutTheSourcePermission() {
        when(catalog.types()).thenReturn(ADDED);
        var raw = new CatalogEntry(1, "پرونده احمدی.pdf", 1, "T_3", "", "", "پرونده احمدی", "", "", "", "", "{}", 0, false, "1");
        var approved = new CatalogEntry(2, "scan7.pdf", 1, "T_3", "", "", "بخشنامه مرخصی", "مرخصی", "", "", "", "{}", 100, true, "1");
        when(catalog.visible(eq(2L), eq("T_3"), anyList())).thenReturn(List.of(raw, approved));

        var list = router.route(2, "لیست بخشنامه‌ها", vectors, 5, .6);
        assertThat(list.directAnswer()).contains("پرونده احمدی", "بخشنامه مرخصی — مرخصی");
        assertThat(list.withoutSources().directAnswer()).contains("2 بخشنامه در 2 فایل", "سند بدون شماره — موضوع ثبت نشده",
                "بخشنامه مرخصی — مرخصی").doesNotContain("احمدی", "scan7");
        // With an attached file the list becomes evidence for the model.
        assertThat(LlmService.RagRetrievalResult.withFiles(list, "attached").withoutSources().contextText())
                .contains("سند بدون شماره").doesNotContain("احمدی");
        var count = router.route(2, "تعداد بخشنامه‌ها", vectors, 5, .6);
        assertThat(count.withoutSources().directAnswer()).isEqualTo(count.directAnswer());
    }

    /** The number stays usable, while the page and the title in the passage header do not reach the model. */
    @Test
    void documentQuestionsKeepTheNumberAndDropThePage() {
        when(text.scoped(eq(List.of(1L)), anyList(), anyInt())).thenReturn(List.of(Document.builder()
                .text("[مناقصه گزارش محرمانه | ماده ۴]\nمبلغ تضمین ده است").score(.9)
                .metadata(Map.of("document_id", 1L, "page", 7, "source", "گزارش محرمانه.pdf",
                        "context_header", "[مناقصه گزارش محرمانه | ماده ۴]")).build()));
        var result = ask("مبلغ تضمین مناقصه 3015 چقدره؟");
        assertThat(result.contextText()).contains("گزارش محرمانه", "7");
        assertThat(result.withoutSources().contextText())
                .contains("[TE-03015]\n[مناقصه | ماده ۴]\nمبلغ تضمین ده است").doesNotContain("محرمانه", "7");
    }

    @Test
    void contextHeadersLoseOnlyTheTitle() {
        assertThat(untitled("نامه احمدی.pdf", "[سند نامه احمدی]")).isEqualTo("[سند]\nمتن");
        assertThat(untitled("ahmadi-1404.pdf", "[سند ahmadi-1404 | موضوع]")).isEqualTo("[سند | موضوع]\nمتن");
        assertThat(untitled("a.pdf", "[سند عنوان تأییدشده | ماده ۱]")).isEqualTo("[سند | ماده ۱]\nمتن");
        assertThat(untitled("x".repeat(80) + ".pdf", "[سند " + "x".repeat(60) + "…]")).isEqualTo("[سند]\nمتن");
        assertThat(untitled("TE-03015.pdf", "[مناقصه TE-03015 | ساختمان]")).isEqualTo("[مناقصه TE-03015 | ساختمان]\nمتن");
        assertThat(untitled("b.pdf", "[قرارداد AB-123 | خدمات]")).isEqualTo("[قرارداد AB-123 | خدمات]\nمتن");
        assertThat(CatalogExtractor.withoutTitle(new Document("[سند] متن", Map.of()), "[سند] متن")).isEqualTo("[سند] متن");
    }

    private static String untitled(String file, String header) {
        String body = header + "\nمتن";
        return CatalogExtractor.withoutTitle(new Document(body, Map.of("source", file, "context_header", header)), body);
    }

    @Test
    void genericLabelsExtractContractMetadata() {
        var row = file(4, "قرارداد.pdf", "شماره قرارداد: AB-123\nموضوع: خدمات پشتیبانی\nتاریخ: ۱۴۰۵/۰۱/۱۲");
        assertThat(row.type()).isEqualTo("CONTRACT");
        assertThat(row.attributes()).contains("۱۴۰۵/۰۱/۱۲");
        assertThat(CatalogQuery.parse("موضوع قرارداد AB-123 چیست؟").keys()).containsExactly(row.key());
        assertThat(file(5, "a.pdf", "متن").group()).isNotEqualTo(file(6, "b.pdf", "متن").group());
    }

    private static final Map<String, String> ADDED = Map.of("TENDER", "مناقصه", "OTHER", "سند", "T_1", "صورت جلسه",
            "T_2", "صورت جلسه هیئت مدیره", "T_3", "بخشنامه");

    @Test
    void addedTypesAreListedCountedAndSelectedByNumber() {
        for (String q : List.of("لیست صورتجلسه‌ها رو بده", "تعداد صورت‌جلسه ها", "چند صورت جلسه داریم؟")) {
            assertThat(CatalogQuery.parse(q, ADDED).type()).as(q).isEqualTo("T_1");
            assertThat(CatalogQuery.parse(q, Map.of())).as(q).isNull();
        }
        assertThat(CatalogQuery.parse("فهرست صورت جلسه هیئت مدیره", ADDED).type()).isEqualTo("T_2");
        assertThat(CatalogQuery.parse("موضوع بخشنامه ۱۲ چیست", ADDED))
                .satisfies(q -> assertThat(q.keys()).containsExactly("12"))
                .satisfies(q -> assertThat(q.type()).isEqualTo("T_3"));
        // A built-in type in the same question keeps its meaning, and a part of a longer word does not count.
        assertThat(CatalogQuery.parse("صورت جلسه مناقصه 3015", ADDED).type()).isEqualTo("TENDER");
        assertThat(CatalogQuery.parse("لیست بخشنامهنویسی", ADDED)).isNull();
        assertThat(CatalogQuery.parse("بخشنامه مرخصی چه می‌گوید؟", ADDED)).isNull();
    }

    @Test
    void severalTypesGroupByTheQuestionAndMissesContinueWithTheNormalSearch() {
        when(catalog.types()).thenReturn(ADDED);
        var tender = file(1, "TE-12.pdf", "موضوع: خرید سیمان");
        var both = new CatalogEntry(1, tender.filename(), 1, "TENDER", "12", "12", "a", "خرید سیمان", "", "", "", "{}",
                100, true, "1", List.of("TENDER", "T_3"));
        var other = new CatalogEntry(2, "b.pdf", 1, "T_3", "12", "12", "b", "پیوست", "", "", "", "{}",
                90, true, "1", List.of("T_3"));
        when(catalog.visible(eq(2L), eq("T_3"), anyList())).thenReturn(List.of(both, other));
        assertThat(router.route(2, "تعداد بخشنامه‌ها", vectors, 5, .6).directAnswer()).isEqualTo("1 بخشنامه در 2 فایل");
        assertThat(router.route(2, "لیست صورت جلسه‌ها", vectors, 5, .6)).isNull();
        // The administrator deleted the built-in contract type.
        assertThat(router.route(2, "لیست قراردادها", vectors, 5, .6)).isNull();
    }
}
