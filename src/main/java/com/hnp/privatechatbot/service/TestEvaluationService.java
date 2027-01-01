package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Per-chatbot answer-quality test suite and background evaluation runner (Phase 16).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Test questions never enter RAG vector indexes, chat sessions, messages, feedback, or user token quotas.</li>
 *   <li>Evaluation executes through the exact same {@link ChatService#openEvidence} and {@link LlmService} path
 *       that live chat uses, ensuring measured results reflect real user behavior.</li>
 *   <li>Whole-number boundary matching prevents {@code 26} from matching {@code 126} after Persian/Latin digit
 *       and separator normalization.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TestEvaluationService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> LIST_STRING = new TypeReference<>() {};

    private final TestQuestionRepository questionRepository;
    private final TestRunRepository runRepository;
    private final TestResultRepository resultRepository;
    private final ChatBotRepository chatBotRepository;
    private final ChatService chatService;
    private final LlmService llmService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MessageFeedbackRepository feedbackRepository;

    /** Prefill payload promoted from a user feedback entry into the new-question modal. */
    public record FeedbackPrefill(Long chatbotId, String question, String sources) {}

    /** Loads feedback question and source names inside a short read-only transaction while enforcing archive boundaries. */
    @Transactional(readOnly = true)
    public Optional<FeedbackPrefill> prefillFromFeedback(Long feedbackId, boolean isFullAdmin) {
        if (feedbackId == null || feedbackRepository == null) {
            return Optional.empty();
        }
        return feedbackRepository.findById(feedbackId).flatMap(fb -> {
            ChatSession session = fb.getSession();
            if (session != null && session.getArchivedAt() != null && !isFullAdmin) {
                return Optional.empty();
            }
            Long botId = session != null && session.getChatBot() != null ? session.getChatBot().getId() : null;
            String sources = RagCitationDto.fromJson(fb.getRagSources()).stream()
                    .map(RagCitationDto::source)
                    .distinct()
                    .collect(java.util.stream.Collectors.joining("\n"));
            return Optional.of(new FeedbackPrefill(botId, fb.getQuestion(), sources));
        });
    }

    /** Virtual-thread background worker driving non-blocking test runs (at most one active run per chatbot). */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /** Bounds concurrent background quality test runs so evaluations never starve live user chat capacity (Perf M1). */
    private final java.util.concurrent.Semaphore runConcurrencyLimiter = new java.util.concurrent.Semaphore(2);
    private final ConcurrentHashMap<Long, Long> activeRunByBot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** Comparison row pairing one question's results across two runs. */
    public record ComparisonRow(
            String question,
            TestResult.Status baseStatus,
            TestResult.Status targetStatus,
            String change, // IMPROVED, REGRESSED, UNCHANGED
            Boolean baseSourceFound,
            Boolean targetSourceFound
    ) {}

    /** Side-by-side summary comparing a baseline run against a target run. */
    public record RunComparison(
            TestRun baseRun,
            TestRun targetRun,
            int commonCount,
            int improvedCount,
            int regressedCount,
            int unchangedCount,
            boolean differentQuestionSets,
            List<ComparisonRow> rows
    ) {}

    // ── Question CRUD, Copy, Import & Export ──────────────────────────────────

    @Transactional(readOnly = true)
    public List<TestQuestion> listQuestions(Long chatbotId) {
        return chatbotId == null ? List.of() : questionRepository.findByChatbotIdOrderByIdDesc(chatbotId);
    }

    @Transactional(readOnly = true)
    public List<TestRun> listRuns(Long chatbotId) {
        return chatbotId == null
                ? runRepository.findTop20ByOrderByStartedAtDescIdDesc()
                : runRepository.findTop20ByChatbotIdOrderByStartedAtDescIdDesc(chatbotId);
    }

    @Transactional(readOnly = true)
    public List<TestResult> listResults(Long runId) {
        return resultRepository.findByRunIdOrderByIdAsc(runId);
    }

    @Transactional(readOnly = true)
    public Optional<TestRun> findRun(Long runId) {
        return runRepository.findById(runId);
    }

    @Transactional
    public TestQuestion saveQuestion(Long id, Long chatbotId, String questionText,
                                     String expectedSourcesText, String requiredFactsText,
                                     boolean expectNoAnswer, String category, String note,
                                     boolean enabled, String actor) {
        if (chatbotId == null || !chatBotRepository.existsById(chatbotId)) {
            throw new IllegalArgumentException("چت‌بات انتخاب‌شده معتبر نیست.");
        }
        String cleanQ = questionText == null ? "" : questionText.trim();
        if (cleanQ.isEmpty()) {
            throw new IllegalArgumentException("متن سؤال آزمون نمی‌تواند خالی باشد.");
        }
        String normalized = normalizePersian(cleanQ);
        if (id == null && questionRepository.existsByChatbotIdAndNormalizedQuestion(chatbotId, normalized)) {
            throw new IllegalArgumentException("سؤالی با همین متن قبلاً برای این چت‌بات ثبت شده است.");
        }

        List<String> expectedSources = splitLines(expectedSourcesText);
        List<String> requiredFacts = splitLines(requiredFactsText);
        if (!expectNoAnswer && expectedSources.isEmpty() && requiredFacts.isEmpty()) {
            throw new IllegalArgumentException("حداقل یک منبع مورد انتظار یا یک نکتهٔ کلیدی (یا گزینه «انتظار بدون پاسخ») را وارد کنید.");
        }

        TestQuestion entity = id != null
                ? questionRepository.findById(id)
                        .orElseThrow(() -> new IllegalArgumentException("سؤال آزمون یافت نشد."))
                : new TestQuestion();
        entity.setChatbotId(chatbotId);
        entity.setQuestion(cleanQ);
        entity.setNormalizedQuestion(normalized);
        entity.setExpectedSourcesJson(toJson(expectedSources));
        entity.setRequiredFactsJson(toJson(requiredFacts));
        entity.setExpectNoAnswer(expectNoAnswer);
        entity.setCategory(category != null && !category.isBlank() ? category.trim() : null);
        entity.setNote(note != null && !note.isBlank() ? note.trim() : null);
        entity.setEnabled(enabled);
        entity.setNeedsReview(false);
        entity.setUpdatedBy(actor);
        entity.setReviewedAt(LocalDateTime.now());
        if (entity.getId() == null) {
            entity.setCreatedBy(actor);
            entity.setCreatedAt(LocalDateTime.now());
        }
        entity.setUpdatedAt(LocalDateTime.now());
        return questionRepository.save(entity);
    }

    @Transactional
    public void toggleQuestionEnabled(Long id) {
        TestQuestion q = questionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("سؤال آزمون یافت نشد."));
        q.setEnabled(!q.isEnabled());
        questionRepository.save(q);
    }

    @Transactional
    public void deleteQuestion(Long id) {
        questionRepository.deleteById(id);
    }

    /** Copies a question to another chatbot and marks it as needing review so sources are confirmed. */
    @Transactional
    public TestQuestion copyQuestionToBot(Long questionId, Long targetBotId, String actor) {
        TestQuestion src = questionRepository.findById(questionId)
                .orElseThrow(() -> new IllegalArgumentException("سؤال مبدأ یافت نشد."));
        if (targetBotId == null || !chatBotRepository.existsById(targetBotId)) {
            throw new IllegalArgumentException("چت‌بات مقصد معتبر نیست.");
        }
        if (questionRepository.existsByChatbotIdAndNormalizedQuestion(targetBotId, src.getNormalizedQuestion())) {
            throw new IllegalArgumentException("این سؤال قبلاً در چت‌بات مقصد وجود دارد.");
        }
        TestQuestion copy = new TestQuestion();
        copy.setChatbotId(targetBotId);
        copy.setQuestion(src.getQuestion());
        copy.setNormalizedQuestion(src.getNormalizedQuestion());
        copy.setExpectedSourcesJson(src.getExpectedSourcesJson());
        copy.setRequiredFactsJson(src.getRequiredFactsJson());
        copy.setExpectNoAnswer(src.isExpectNoAnswer());
        copy.setCategory(src.getCategory());
        copy.setNote(src.getNote());
        copy.setEnabled(true);
        copy.setNeedsReview(true);
        copy.setCreatedBy(actor);
        copy.setUpdatedBy(actor);
        return questionRepository.save(copy);
    }

    /** Exports a chatbot's test questions as JSON (compatible with {@code golden-questions.json}). */
    @Transactional(readOnly = true)
    public String exportQuestionsJson(Long chatbotId) {
        List<Map<String, Object>> payload = new ArrayList<>();
        for (TestQuestion q : questionRepository.findByChatbotIdOrderByIdDesc(chatbotId)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("question", q.getQuestion());
            row.put("expectedSources", parseStringList(q.getExpectedSourcesJson()));
            row.put("requiredFacts", parseStringList(q.getRequiredFactsJson()));
            row.put("expectNoAnswer", q.isExpectNoAnswer());
            row.put("category", q.getCategory() != null ? q.getCategory() : "");
            row.put("note", q.getNote() != null ? q.getNote() : "");
            row.put("enabled", q.isEnabled());
            payload.add(row);
        }
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed exporting test questions", ex);
        }
    }

    /** Imports questions from JSON array (or object with {@code questions} array) skipping duplicates. */
    @Transactional
    public int importQuestionsJson(Long chatbotId, String rawJson, String actor) {
        if (chatbotId == null || !chatBotRepository.existsById(chatbotId)) {
            throw new IllegalArgumentException("چت‌بات انتخاب‌شده معتبر نیست.");
        }
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("فایل یا متن JSON خالی است.");
        }
        try {
            JsonNode root = JSON.readTree(rawJson);
            JsonNode array = root.isArray() ? root : root.path("questions");
            if (!array.isArray()) {
                throw new IllegalArgumentException("ساختار JSON باید آرایه‌ای از سوالات باشد.");
            }
            int imported = 0;
            for (JsonNode item : array) {
                String qText = item.path("question").asText("").trim();
                if (qText.isEmpty()) continue;
                String norm = normalizePersian(qText);
                if (questionRepository.existsByChatbotIdAndNormalizedQuestion(chatbotId, norm)) continue;

                List<String> sources = readJsonStringArray(item.path("expectedSources"));
                if (sources.isEmpty()) sources = readJsonStringArray(item.path("expected_sources"));
                List<String> facts = readJsonStringArray(item.path("requiredFacts"));
                if (facts.isEmpty()) facts = readJsonStringArray(item.path("required_facts"));
                boolean noAns = item.path("expectNoAnswer").asBoolean(item.path("expect_no_answer").asBoolean(false));

                TestQuestion entity = new TestQuestion();
                entity.setChatbotId(chatbotId);
                entity.setQuestion(qText);
                entity.setNormalizedQuestion(norm);
                entity.setExpectedSourcesJson(toJson(sources));
                entity.setRequiredFactsJson(toJson(facts));
                entity.setExpectNoAnswer(noAns);
                entity.setCategory(item.path("category").asText("").trim());
                entity.setNote(item.path("note").asText("").trim());
                entity.setEnabled(item.path("enabled").asBoolean(true));
                entity.setNeedsReview(true);
                entity.setCreatedBy(actor);
                entity.setUpdatedBy(actor);
                questionRepository.save(entity);
                imported++;
            }
            return imported;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("ساختار JSON معتبر نیست: " + ex.getMessage());
        }
    }

    // ── Background Run Orchestration ──────────────────────────────────────────

    /** Starts a background evaluation run (at most one active run per chatbot). */
    public TestRun startRun(Long chatbotId, TestRun.Mode mode, User actor) {
        ChatBot bot = chatBotRepository.findById(chatbotId)
                .orElseThrow(() -> new IllegalArgumentException("چت‌بات یافت نشد."));
        if (actor != null && !actor.hasRole("ROLE_ADMIN")) {
            chatService.verifyAccess(actor, bot);
        }
        List<TestQuestion> questions = questionRepository.findByChatbotIdAndEnabledTrueOrderByIdAsc(chatbotId);
        if (questions.isEmpty()) {
            throw new IllegalArgumentException("هیچ سؤال فعالِ آزمونی برای این چت‌بات ثبت نشده است.");
        }

        TestRun run = new TestRun();
        run.setChatbotId(chatbotId);
        run.setMode(mode != null ? mode : TestRun.Mode.SOURCES_ONLY);
        run.setStatus(TestRun.Status.QUEUED);
        run.setStartedBy(actor != null ? actor.getUsername() : "admin");
        run.setTotalQuestions(questions.size());
        run.setConfigSnapshotJson(buildConfigSnapshot(bot));
        run.setStartedAt(LocalDateTime.now());
        TestRun saved = runRepository.save(run);

        Long existing = activeRunByBot.putIfAbsent(chatbotId, saved.getId());
        if (existing != null) {
            runRepository.deleteById(saved.getId());
            throw new IllegalStateException("یک اجرای آزمون هم‌اکنون برای این چت‌بات در حال انجام است (#" + existing + ").");
        }

        AtomicBoolean cancelled = new AtomicBoolean(false);
        cancelFlags.put(saved.getId(), cancelled);
        executor.execute(() -> executeRun(saved.getId(), bot, questions, actor, cancelled));
        return saved;
    }

    /** Synchronously executes a run (also useful for deterministic unit/integration tests). */
    public TestRun runSynchronously(Long chatbotId, TestRun.Mode mode, User actor) {
        ChatBot bot = chatBotRepository.findById(chatbotId)
                .orElseThrow(() -> new IllegalArgumentException("چت‌بات یافت نشد."));
        if (actor != null && !actor.hasRole("ROLE_ADMIN")) {
            chatService.verifyAccess(actor, bot);
        }
        List<TestQuestion> questions = questionRepository.findByChatbotIdAndEnabledTrueOrderByIdAsc(chatbotId);
        if (questions.isEmpty()) {
            throw new IllegalArgumentException("هیچ سؤال فعالِ آزمونی برای این چت‌بات ثبت نشده است.");
        }
        TestRun run = new TestRun();
        run.setChatbotId(chatbotId);
        run.setMode(mode != null ? mode : TestRun.Mode.SOURCES_ONLY);
        run.setStatus(TestRun.Status.QUEUED);
        run.setStartedBy(actor != null ? actor.getUsername() : "admin");
        run.setTotalQuestions(questions.size());
        run.setConfigSnapshotJson(buildConfigSnapshot(bot));
        run.setStartedAt(LocalDateTime.now());
        TestRun saved = runRepository.save(run);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        executeRun(saved.getId(), bot, questions, actor, cancelled);
        return runRepository.findById(saved.getId()).orElse(saved);
    }

    /** Requests cancellation of a running test run. */
    public void cancelRun(Long runId) {
        AtomicBoolean flag = cancelFlags.get(runId);
        if (flag != null) {
            flag.set(true);
        }
        runRepository.findById(runId).ifPresent(r -> {
            if (r.getStatus() == TestRun.Status.QUEUED || r.getStatus() == TestRun.Status.RUNNING) {
                r.setStatus(TestRun.Status.CANCELLED);
                r.setFinishedAt(LocalDateTime.now());
                runRepository.save(r);
            }
        });
    }

    /** Records a reviewer's manual PASS/FAIL overrule on a single test result. */
    @Transactional
    public void overrideResult(Long resultId, String overrideStatus, String note) {
        TestResult res = resultRepository.findById(resultId)
                .orElseThrow(() -> new IllegalArgumentException("نتیجه آزمون یافت نشد."));
        if (overrideStatus == null || overrideStatus.isBlank()) {
            res.setManualOverride(null);
        } else {
            String upper = overrideStatus.trim().toUpperCase(Locale.ROOT);
            if (!"PASS".equals(upper) && !"FAIL".equals(upper)) {
                throw new IllegalArgumentException("مقدار بازبینی دستی باید PASS یا FAIL باشد.");
            }
            res.setManualOverride(upper);
        }
        res.setManualNote(note != null && !note.isBlank() ? note.trim() : null);
        resultRepository.save(res);
    }

    /** Compares two completed runs side by side across common questions. */
    @Transactional(readOnly = true)
    public RunComparison compareRuns(Long baseRunId, Long targetRunId) {
        TestRun baseRun = runRepository.findById(baseRunId)
                .orElseThrow(() -> new IllegalArgumentException("اجرای مبنا یافت نشد."));
        TestRun targetRun = runRepository.findById(targetRunId)
                .orElseThrow(() -> new IllegalArgumentException("اجرای مقصد یافت نشد."));
        List<TestResult> baseResults = resultRepository.findByRunIdOrderByIdAsc(baseRunId);
        List<TestResult> targetResults = resultRepository.findByRunIdOrderByIdAsc(targetRunId);

        Map<String, TestResult> baseByKey = new LinkedHashMap<>();
        for (TestResult r : baseResults) baseByKey.put(resultMatchKey(r), r);
        Map<String, TestResult> targetByKey = new LinkedHashMap<>();
        for (TestResult r : targetResults) targetByKey.put(resultMatchKey(r), r);

        boolean differentSets = !baseByKey.keySet().equals(targetByKey.keySet());
        List<ComparisonRow> rows = new ArrayList<>();
        int improved = 0, regressed = 0, unchanged = 0;

        for (var entry : baseByKey.entrySet()) {
            TestResult t = targetByKey.get(entry.getKey());
            if (t == null) continue;
            TestResult b = entry.getValue();
            TestResult.Status bs = b.getEffectiveStatus();
            TestResult.Status ts = t.getEffectiveStatus();
            int bScore = statusScore(bs);
            int tScore = statusScore(ts);
            String change;
            if (tScore > bScore) {
                change = "IMPROVED";
                improved++;
            } else if (tScore < bScore) {
                change = "REGRESSED";
                regressed++;
            } else {
                change = "UNCHANGED";
                unchanged++;
            }
            rows.add(new ComparisonRow(b.getQuestionSnapshot(), bs, ts, change, b.getSourceFound(), t.getSourceFound()));
        }
        return new RunComparison(baseRun, targetRun, rows.size(), improved, regressed, unchanged, differentSets, rows);
    }

    private void executeRun(Long runId, ChatBot bot, List<TestQuestion> questions, User actor, AtomicBoolean cancelled) {
        boolean acquired = false;
        try {
            runConcurrencyLimiter.acquire();
            acquired = true;
            TestRun run = runRepository.findById(runId).orElse(null);
            if (run == null) return;
            run.setStatus(TestRun.Status.RUNNING);
            runRepository.save(run);

            int completed = 0;
            int sourcesFound = 0;
            int answersCorrect = 0;
            int unmeasured = 0;
            long totalTokens = 0L;

            for (TestQuestion q : questions) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    run.setStatus(TestRun.Status.CANCELLED);
                    run.setFinishedAt(LocalDateTime.now());
                    runRepository.save(run);
                    return;
                }
                TestResult result = evaluateSingleQuestion(run, bot, q, actor);
                resultRepository.save(result);

                completed++;
                totalTokens += result.getTokensUsed();
                if (result.getStatus() == TestResult.Status.UNMEASURED) {
                    unmeasured++;
                } else {
                    if (Boolean.TRUE.equals(result.getSourceFound())) sourcesFound++;
                    if (Boolean.TRUE.equals(result.getAnswerCorrect()) || Boolean.TRUE.equals(result.getNoAnswerCorrect())) {
                        answersCorrect++;
                    }
                }
                run.setCompletedQuestions(completed);
                run.setSourcesFoundCount(sourcesFound);
                run.setAnswersCorrectCount(answersCorrect);
                run.setUnmeasuredCount(unmeasured);
                run.setEstimatedTokens(totalTokens);
                runRepository.save(run);
            }

            run.setStatus(TestRun.Status.COMPLETED);
            run.setFinishedAt(LocalDateTime.now());
            runRepository.save(run);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.error("Test run #{} failed: {}", runId, ex.getMessage(), ex);
            runRepository.findById(runId).ifPresent(r -> {
                r.setStatus(TestRun.Status.FAILED);
                r.setErrorMessage(ex.getMessage() != null ? ex.getMessage().substring(0, Math.min(480, ex.getMessage().length())) : "Run failed");
                r.setFinishedAt(LocalDateTime.now());
                runRepository.save(r);
            });
        } finally {
            if (acquired) {
                runConcurrencyLimiter.release();
            }
            activeRunByBot.remove(bot.getId(), runId);
            cancelFlags.remove(runId);
        }
    }

    private TestResult evaluateSingleQuestion(TestRun run, ChatBot bot, TestQuestion q, User actor) {
        long startMs = System.currentTimeMillis();
        List<String> expectedSources = parseStringList(q.getExpectedSourcesJson());
        List<String> requiredFacts = parseStringList(q.getRequiredFactsJson());

        TestResult res = new TestResult();
        res.setRunId(run.getId());
        res.setQuestionId(q.getId());
        res.setQuestionSnapshot(q.getQuestion());
        res.setExpectedSnapshotJson(toJson(Map.of(
                "expectedSources", expectedSources,
                "requiredFacts", requiredFacts,
                "expectNoAnswer", q.isExpectNoAnswer()
        )));

        try {
            // Execute through the exact same evidence-opening path as live chat without creating any session/messages.
            ChatService.OpenedEvidence opened = chatService.openEvidence(
                    actor, bot, null, List.of(), q.getQuestion(), "", List.of(), "AUTO", false);
            LlmService.RagRetrievalResult rag = opened.rag();
            List<RagCitationDto> citations = rag != null && rag.citations() != null ? rag.citations() : List.of();
            List<String> actualSources = citations.stream().map(RagCitationDto::source).distinct().toList();
            res.setActualSourcesJson(toJson(actualSources));

            boolean noEvidenceReturned = (rag == null || ((rag.contextText() == null || rag.contextText().isBlank())
                    && citations.isEmpty()));

            if (q.isExpectNoAnswer()) {
                res.setNoAnswerCorrect(noEvidenceReturned);
                res.setSourceFound(noEvidenceReturned);
            } else {
                Integer rank = findFirstMatchingSourceRank(actualSources, expectedSources);
                res.setFirstSourceRank(rank);
                res.setSourceFound(expectedSources.isEmpty() ? !actualSources.isEmpty() : (rank != null));
            }

            if (run.getMode() == TestRun.Mode.SOURCES_AND_ANSWERS) {
                String answer;
                if (rag != null && rag.directAnswer() != null) {
                    answer = rag.directAnswer();
                } else {
                    answer = llmService.chatWithRag(bot, List.of(), q.getQuestion(),
                            rag != null ? rag : LlmService.RagRetrievalResult.empty(), false);
                }
                res.setActualAnswer(answer);
                long tokens = ChatService.estimatePromptTokens(List.of(), q.getQuestion(), rag)
                        + ChatService.estimateTokens(answer);
                res.setTokensUsed(tokens);

                if (q.isExpectNoAnswer()) {
                    boolean refusedProperly = noEvidenceReturned || looksLikeNoAnswer(answer, bot);
                    res.setNoAnswerCorrect(refusedProperly);
                    res.setAnswerCorrect(refusedProperly);
                    res.setStatus(refusedProperly ? TestResult.Status.PASS : TestResult.Status.FAIL);
                } else if (requiredFacts.isEmpty()) {
                    res.setStatus(Boolean.TRUE.equals(res.getSourceFound())
                            ? TestResult.Status.REVIEW : TestResult.Status.FAIL);
                } else {
                    boolean allFactsPresent = requiredFacts.stream().allMatch(f -> containsWholeFact(answer, f));
                    res.setAnswerCorrect(allFactsPresent);
                    boolean pass = allFactsPresent && (expectedSources.isEmpty() || Boolean.TRUE.equals(res.getSourceFound()));
                    res.setStatus(pass ? TestResult.Status.PASS : TestResult.Status.FAIL);
                }
            } else {
                boolean pass = q.isExpectNoAnswer()
                        ? Boolean.TRUE.equals(res.getNoAnswerCorrect())
                        : Boolean.TRUE.equals(res.getSourceFound());
                res.setStatus(pass ? TestResult.Status.PASS : TestResult.Status.FAIL);
            }
        } catch (RuntimeException ex) {
            // Unreachable model or embedding backend is marked UNMEASURED rather than a false FAIL (Phase 16.3).
            // Never expose raw internal exception messages in the persisted test result table (Sec #4).
            log.warn("Test question #{} unmeasured in run #{}: {}", q.getId(), run.getId(), ex.getMessage());
            res.setStatus(TestResult.Status.UNMEASURED);
            res.setActualAnswer("سرویس مدل یا جستجوی اسناد در دسترس نبود.");
        }
        res.setLatencyMs(Math.max(1L, System.currentTimeMillis() - startMs));
        return res;
    }

    // ── Deterministic Persian Scoring Helpers (Phase 16.4) ────────────────────

    /**
     * Checks whether {@code requiredFact} appears inside {@code answer} after Persian/Arabic/digit/separator
     * normalization, enforcing whole-number boundaries so {@code 26} never matches {@code 126}.
     */
    public static boolean containsWholeFact(String answer, String requiredFact) {
        if (answer == null || requiredFact == null || requiredFact.isBlank()) {
            return false;
        }
        String normAns = normalizeForFactMatch(answer);
        String normFact = normalizeForFactMatch(requiredFact);
        if (normFact.isEmpty()) return false;

        boolean startsWithDigit = Character.isDigit(normFact.charAt(0));
        boolean endsWithDigit = Character.isDigit(normFact.charAt(normFact.length() - 1));
        String pattern = (startsWithDigit ? "(?<![0-9])" : "")
                + Pattern.quote(normFact)
                + (endsWithDigit ? "(?![0-9])" : "");
        return Pattern.compile(pattern).matcher(normAns).find();
    }

    /** Normalizes Persian/Arabic letters, digits, thousands separators, and date slashes for fact scoring. */
    public static String normalizeForFactMatch(String text) {
        String folded = RagLookup.fold(text);
        // Strip thousands separators between digits (e.g. 1,200,000 or 1٬200٬000 -> 1200000).
        folded = folded.replaceAll("(?<=[0-9])[,٬،](?=[0-9])", "");
        // Unify date separators (- and /).
        folded = folded.replaceAll("(?<=[0-9])/(?=[0-9])", "-");
        return folded.replaceAll("\\s+", " ").trim();
    }

    public static String normalizePersian(String text) {
        return RagLookup.fold(text).replaceAll("\\s+", " ").trim();
    }

    private static Integer findFirstMatchingSourceRank(List<String> actualSources, List<String> expectedSources) {
        if (actualSources.isEmpty() || expectedSources.isEmpty()) return null;
        List<String> normExpected = expectedSources.stream().map(TestEvaluationService::normalizePersian).toList();
        for (int i = 0; i < actualSources.size(); i++) {
            String normActual = normalizePersian(actualSources.get(i));
            for (String exp : normExpected) {
                if (!exp.isEmpty() && (normActual.contains(exp) || exp.contains(normActual))) {
                    return i + 1;
                }
            }
        }
        return null;
    }

    private static boolean looksLikeNoAnswer(String answer, ChatBot bot) {
        if (answer == null || answer.isBlank()) return true;
        String norm = normalizePersian(answer);
        String configured = normalizePersian(DocumentsOnlyPolicy.noAnswer(bot));
        if (!configured.isEmpty() && norm.contains(configured)) return true;
        return norm.contains("پیدا نشد") || norm.contains("یافت نشد") || norm.contains("اطلاعاتی در اسناد")
                || norm.contains("در اسناد موجود نیست") || norm.contains("not found in");
    }

    private static String buildConfigSnapshot(ChatBot bot) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("chatbotId", bot.getId());
        snap.put("chatbotName", bot.getName());
        snap.put("provider", bot.getLlmProvider() != null ? bot.getLlmProvider().name() : "GLOBAL");
        snap.put("model", bot.getLlmModel() != null ? bot.getLlmModel() : "global-default");
        snap.put("ragEnabled", bot.isRagEnabled());
        snap.put("documentsOnly", bot.isDocumentsOnly());
        snap.put("temperature", bot.getLlmTemperature());
        snap.put("topP", bot.getLlmTopP());
        snap.put("systemPromptSha256", sha256Short(bot.getSystemPrompt()));
        return toJson(snap);
    }

    private static String sha256Short(String text) {
        if (text == null || text.isBlank()) return "";
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception e) {
            return "";
        }
    }

    private static int statusScore(TestResult.Status s) {
        return switch (s) {
            case PASS -> 3;
            case REVIEW -> 2;
            case UNMEASURED -> 1;
            case FAIL -> 0;
        };
    }

    private static String resultMatchKey(TestResult r) {
        return r.getQuestionId() != null ? ("id:" + r.getQuestionId()) : ("q:" + normalizePersian(r.getQuestionSnapshot()));
    }

    public static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> list = JSON.readValue(json, LIST_STRING);
            return list != null ? list : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> readJsonStringArray(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : node) {
            String s = n.asText("").trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isBlank()) return List.of();
        return Arrays.stream(text.split("[\\r\\n]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception ex) {
            return "[]";
        }
    }
}
