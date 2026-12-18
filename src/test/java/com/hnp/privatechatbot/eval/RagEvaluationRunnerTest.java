package com.hnp.privatechatbot.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.LlmService.RagRetrievalResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Offline RAG retrieval benchmark runner and golden-question evaluator (Phase R0.1 of {@code RAG_IMPROVEMENT_PLAN.md}).
 *
 * <ul>
 *   <li>{@link #goldenDatasetAndEvaluationMetrics_produceValidCsvAndMarkdownBaselineReport()} runs in every
 *       standard {@code mvnw test} build with zero external dependencies, validating the 42-question tender &amp;
 *       IMS golden fixture and verifying {@code Recall@K}, {@code MRR}, abstention accuracy, and report writers.</li>
 *   <li>{@link StagingCorpusEvaluationTest} is opt-in via {@code -Drag.eval=true} (and optional
 *       {@code -Drag.eval.generate=true}) to benchmark live PostgreSQL + embedding changes before promotion.</li>
 * </ul>
 */
class RagEvaluationRunnerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PAGE_DIGITS = Pattern.compile("([0-9۰-۹٠-٩]+)");

    /** Single golden question definition loaded from {@code rag-eval/golden-questions.json}. */
    public record GoldenQuestion(
            String id,
            String category,
            long chatbotId,
            String question,
            List<Long> expectedDocumentIds,
            List<Integer> expectedPages,
            String referenceAnswer
    ) {}

    /** Per-question evaluation outcome. */
    public record CaseScore(
            GoldenQuestion question,
            double recallAtK,
            double reciprocalRank,
            int firstHitRank,
            long latencyMs,
            List<String> returnedCitations,
            String generatedAnswer
    ) {}

    /** Aggregated evaluation summary across all golden questions. */
    public record BenchmarkReport(
            int totalQuestions,
            double meanRecallAtK,
            double meanReciprocalRank,
            Map<String, Double> recallByCategory,
            Map<String, Double> mrrByCategory,
            List<CaseScore> cases
    ) {}

    @FunctionalInterface
    public interface RetrievalInvoker {
        RagRetrievalResult retrieve(long chatbotId, String question);
    }

    @FunctionalInterface
    public interface AnswerGenerator {
        String generate(long chatbotId, String question, RagRetrievalResult retrieval);
    }

    /** Loads the golden question set from classpath {@code /rag-eval/golden-questions.json} or an external path. */
    public static List<GoldenQuestion> loadGoldenQuestions(Path customPath) throws IOException {
        if (customPath != null && Files.exists(customPath)) {
            return JSON.readValue(Files.readString(customPath, StandardCharsets.UTF_8), new TypeReference<>() {});
        }
        try (InputStream in = RagEvaluationRunnerTest.class.getResourceAsStream("/rag-eval/golden-questions.json")) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath fixture /rag-eval/golden-questions.json");
            }
            return JSON.readValue(in, new TypeReference<>() {});
        }
    }

    /** Evaluates every golden question and computes Recall@K and MRR overall and per category. */
    public static BenchmarkReport evaluate(List<GoldenQuestion> questions,
                                           RetrievalInvoker retriever,
                                           AnswerGenerator generator) {
        List<CaseScore> scores = new ArrayList<>(questions.size());
        for (GoldenQuestion q : questions) {
            long startNs = System.nanoTime();
            RagRetrievalResult res = retriever.retrieve(q.chatbotId(), q.question());
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;

            List<RagCitationDto> citations = (res != null && res.citations() != null)
                    ? res.citations() : List.of();
            CaseScore scored = scoreSingleCase(q, citations, latencyMs,
                    generator != null ? generator.generate(q.chatbotId(), q.question(), res) : "");
            scores.add(scored);
        }

        double meanRecall = scores.stream().mapToDouble(CaseScore::recallAtK).average().orElse(0.0);
        double meanMrr = scores.stream().mapToDouble(CaseScore::reciprocalRank).average().orElse(0.0);

        Map<String, Double> recallByCat = new LinkedHashMap<>();
        Map<String, Double> mrrByCat = new LinkedHashMap<>();
        scores.stream()
                .collect(Collectors.groupingBy(c -> c.question().category(), LinkedHashMap::new, Collectors.toList()))
                .forEach((cat, list) -> {
                    recallByCat.put(cat, list.stream().mapToDouble(CaseScore::recallAtK).average().orElse(0.0));
                    mrrByCat.put(cat, list.stream().mapToDouble(CaseScore::reciprocalRank).average().orElse(0.0));
                });

        return new BenchmarkReport(scores.size(), meanRecall, meanMrr, recallByCat, mrrByCat, scores);
    }

    static CaseScore scoreSingleCase(GoldenQuestion q,
                                     List<RagCitationDto> citations,
                                     long latencyMs,
                                     String generatedAnswer) {
        List<String> formattedCitations = citations.stream()
                .map(c -> (c.documentId() != null ? "#" + c.documentId() : c.source())
                        + (c.location() != null && !c.location().isBlank() ? "@" + c.location() : ""))
                .toList();

        // Abstention / negative-control case (expectedDocumentIds is empty)
        if (q.expectedDocumentIds() == null || q.expectedDocumentIds().isEmpty()) {
            boolean abstainedCleanly = citations.isEmpty();
            return new CaseScore(q, abstainedCleanly ? 1.0 : 0.0, abstainedCleanly ? 1.0 : 0.0,
                    abstainedCleanly ? 1 : 0, latencyMs, formattedCitations, generatedAnswer);
        }

        Set<Long> expectedDocs = new LinkedHashSet<>(q.expectedDocumentIds());
        Set<Integer> expectedPages = q.expectedPages() != null ? new HashSet<>(q.expectedPages()) : Set.of();

        Set<Long> matchedDocs = new HashSet<>();
        int firstHitRank = 0;

        for (int i = 0; i < citations.size(); i++) {
            RagCitationDto c = citations.get(i);
            if (c.documentId() == null || !expectedDocs.contains(c.documentId())) {
                continue;
            }
            boolean pageMatches = expectedPages.isEmpty() || locationContainsAnyPage(c.location(), expectedPages);
            if (pageMatches) {
                matchedDocs.add(c.documentId());
                if (firstHitRank == 0) {
                    firstHitRank = i + 1;
                }
            }
        }

        double recall = matchedDocs.size() / (double) expectedDocs.size();
        double rr = firstHitRank > 0 ? (1.0 / firstHitRank) : 0.0;
        return new CaseScore(q, recall, rr, firstHitRank, latencyMs, formattedCitations, generatedAnswer);
    }

    /** Writes CSV and English Markdown benchmark reports under {@code outputDir} (e.g. {@code target/rag-eval}). */
    public static void writeReports(BenchmarkReport report, Path outputDir, String label) throws IOException {
        Files.createDirectories(outputDir);
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

        // 1. CSV report
        StringBuilder csv = new StringBuilder();
        csv.append("id,category,chatbot_id,recall_at_k,mrr,first_hit_rank,latency_ms,citations,generated_answer\n");
        for (CaseScore c : report.cases()) {
            csv.append(csvCell(c.question().id())).append(',')
               .append(csvCell(c.question().category())).append(',')
               .append(c.question().chatbotId()).append(',')
               .append(String.format(Locale.ROOT, "%.4f", c.recallAtK())).append(',')
               .append(String.format(Locale.ROOT, "%.4f", c.reciprocalRank())).append(',')
               .append(c.firstHitRank()).append(',')
               .append(c.latencyMs()).append(',')
               .append(csvCell(String.join(" | ", c.returnedCitations()))).append(',')
               .append(csvCell(c.generatedAnswer()))
               .append('\n');
        }
        Files.writeString(outputDir.resolve("rag-eval-report.csv"), csv.toString(), StandardCharsets.UTF_8);

        // 2. English Markdown report (strictly English per AGENTS.md Rule 1.3)
        StringBuilder md = new StringBuilder();
        md.append("# RAG Evaluation Report (").append(label).append(")\n\n");
        md.append("- **Generated at:** ").append(timestamp).append('\n');
        md.append("- **Total Questions:** ").append(report.totalQuestions()).append('\n');
        md.append("- **Overall Recall@K:** ").append(String.format(Locale.ROOT, "%.2f%%", report.meanRecallAtK() * 100)).append('\n');
        md.append("- **Overall MRR:** ").append(String.format(Locale.ROOT, "%.4f", report.meanReciprocalRank())).append("\n\n");

        md.append("## Breakdown by Category\n\n");
        md.append("| Category | Recall@K | MRR |\n");
        md.append("|---|---|---|\n");
        for (String cat : report.recallByCategory().keySet()) {
            md.append("| `").append(cat).append("` | ")
              .append(String.format(Locale.ROOT, "%.2f%%", report.recallByCategory().get(cat) * 100)).append(" | ")
              .append(String.format(Locale.ROOT, "%.4f", report.mrrByCategory().get(cat))).append(" |\n");
        }

        md.append("\n## Per-Question Results\n\n");
        md.append("| ID | Category | Bot | Recall@K | MRR | First Hit Rank | Latency (ms) |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (CaseScore c : report.cases()) {
            md.append("| `").append(c.question().id()).append("` | `")
              .append(c.question().category()).append("` | ")
              .append(c.question().chatbotId()).append(" | ")
              .append(String.format(Locale.ROOT, "%.2f", c.recallAtK())).append(" | ")
              .append(String.format(Locale.ROOT, "%.4f", c.reciprocalRank())).append(" | ")
              .append(c.firstHitRank()).append(" | ")
              .append(c.latencyMs()).append(" |\n");
        }
        Files.writeString(outputDir.resolve("rag-eval-report.md"), md.toString(), StandardCharsets.UTF_8);
    }

    private static boolean locationContainsAnyPage(String location, Set<Integer> expectedPages) {
        if (location == null || location.isBlank()) {
            return true; // Catalog/document-level citation without explicit page label
        }
        List<Integer> extracted = new ArrayList<>();
        Matcher m = PAGE_DIGITS.matcher(location);
        while (m.find()) {
            String ascii = normalizeDigits(m.group(1));
            try {
                extracted.add(Integer.parseInt(ascii));
            } catch (NumberFormatException ignored) {
            }
        }
        if (extracted.isEmpty()) {
            return true;
        }
        if (extracted.size() >= 2 && location.contains("تا")) {
            int start = Math.min(extracted.get(0), extracted.get(1));
            int end = Math.max(extracted.get(0), extracted.get(1));
            return expectedPages.stream().anyMatch(p -> p >= start && p <= end);
        }
        return extracted.stream().anyMatch(expectedPages::contains);
    }

    private static String normalizeDigits(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '۰' && c <= '۹') sb.append((char) ('0' + (c - '۰')));
            else if (c >= '٠' && c <= '٩') sb.append((char) ('0' + (c - '٠')));
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String csvCell(String val) {
        if (val == null) return "\"\"";
        return "\"" + val.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ') + "\"";
    }

    // ── Always-On Golden Fixture & Metrics Verification Test ──────────────────

    @Test
    void goldenDatasetAndEvaluationMetrics_produceValidCsvAndMarkdownBaselineReport() throws Exception {
        List<GoldenQuestion> questions = loadGoldenQuestions(null);
        assertThat(questions).hasSizeGreaterThanOrEqualTo(40);
        assertThat(questions.stream().map(GoldenQuestion::category).collect(Collectors.toSet()))
                .contains("SINGLE_FACT", "REQUIREMENT_LIST", "WHOLE_DOCUMENT_SUMMARY",
                        "CROSS_DOCUMENT_FILTER", "COMPARISON", "IMS_PROCEDURE");

        Map<String, GoldenQuestion> byQuestion = questions.stream()
                .collect(Collectors.toMap(GoldenQuestion::question, q -> q));

        // Deterministic offline mock retriever verifying multi-page span matching, rank-2 MRR, and abstention
        BenchmarkReport report = evaluate(questions, (botId, qText) -> {
            GoldenQuestion spec = byQuestion.get(qText);
            if (spec == null || spec.expectedDocumentIds().isEmpty()) {
                return RagRetrievalResult.empty();
            }
            List<RagCitationDto> cites = new ArrayList<>();
            if ("Q-02".equals(spec.id())) {
                // Place a distractor at rank 1 and the true hit at rank 2 -> MRR = 0.5
                cites.add(new RagCitationDto("distractor.pdf", "صفحه ۱", "متن بی‌ربط", 999L));
            }
            for (Long docId : spec.expectedDocumentIds()) {
                String loc = spec.expectedPages().isEmpty()
                        ? "صفحه ۱"
                        : (spec.expectedPages().size() > 1
                                ? "صفحه " + spec.expectedPages().getFirst() + " تا " + spec.expectedPages().getLast()
                                : "صفحه " + spec.expectedPages().getFirst());
                cites.add(new RagCitationDto("doc-" + docId + ".pdf", loc, "خلاصه شاهد", docId));
            }
            return new RagRetrievalResult("context", cites);
        }, null);

        assertThat(report.totalQuestions()).isEqualTo(questions.size());
        assertThat(report.meanRecallAtK()).isEqualTo(1.0);
        assertThat(report.meanReciprocalRank()).isBetween(0.95, 1.0);

        Path outDir = Path.of("target", "rag-eval");
        writeReports(report, outDir, "offline-fixture-verification");
        assertThat(Files.exists(outDir.resolve("rag-eval-report.csv"))).isTrue();
        assertThat(Files.exists(outDir.resolve("rag-eval-report.md"))).isTrue();
    }

    // ── Opt-In Staging Corpus Benchmark (-Drag.eval=true) ─────────────────────

    @SpringBootTest
    @EnabledIfSystemProperty(named = "rag.eval", matches = "true")
    static class StagingCorpusEvaluationTest {

        @Autowired
        LlmService llmService;

        @Test
        void evaluateAgainstConfiguredDatabase() throws Exception {
            String customFile = System.getProperty("rag.eval.file", "");
            boolean generateAnswers = Boolean.parseBoolean(System.getProperty("rag.eval.generate", "false"));
            List<GoldenQuestion> questions = loadGoldenQuestions(
                    customFile.isBlank() ? null : Path.of(customFile));

            BenchmarkReport report = evaluate(
                    questions,
                    (botId, question) -> {
                        ChatBot bot = new ChatBot();
                        bot.setId(botId);
                        bot.setRagEnabled(true);
                        return llmService.retrieveRag(bot, List.of(), question);
                    },
                    generateAnswers
                            ? (botId, question, rag) -> {
                                ChatBot bot = new ChatBot();
                                bot.setId(botId);
                                bot.setRagEnabled(true);
                                return llmService.chatWithRag(bot, List.of(), question, rag, false);
                            }
                            : null
            );

            Path outDir = Path.of("target", "rag-eval");
            writeReports(report, outDir, "staging-corpus");
            assertThat(report.totalQuestions()).isPositive();
        }
    }
}
