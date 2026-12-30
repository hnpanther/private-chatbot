package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.entity.KnowledgeDocument.Validity;
import com.hnp.privatechatbot.service.DocumentCatalogService;
import com.hnp.privatechatbot.service.KnowledgeDocumentService;
import com.hnp.privatechatbot.service.LlmService;
import com.hnp.privatechatbot.service.PublicChatService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Runs all migrations and the PostgreSQL-only retrieval statements against pgvector, because H2 has no
 * {@code vector_store}. Uses its own container and the image of the deployment, and is skipped without Docker.
 */
@SpringBootTest(properties = "spring.autoconfigure.exclude="
        + "org.springframework.ai.model.ollama.autoconfigure.OllamaChatAutoConfiguration,"
        + "org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingAutoConfiguration")
@DirtiesContext
class PostgresRetrievalTest {

    private static final String CONTAINER = "pcb-postgres-retrieval-test";
    private static final String PASSWORD = "suite-only";
    private static boolean started;

    @MockitoBean EmbeddingModel embeddings;
    @Autowired JdbcTemplate db;
    @Autowired ScopedVectorSearch vectors;
    @Autowired RagTextRepository text;
    @Autowired LlmService llm;
    @Autowired DocumentCatalogService catalog;
    @Autowired KnowledgeDocumentService documents;
    @Autowired KnowledgeDocumentRepository files;
    @Autowired ChatBotRepository bots;
    @Autowired DepartmentRepository departments;
    @Autowired PublicChatService publicChat;
    @Autowired PublicChatUsageRepository usage;
    @Autowired ChatbotAccessRepository links;
    @Autowired com.hnp.privatechatbot.service.ChatbotAccessService access;
    @Autowired UserRepository people;

    private ChatBot bot;

    private static String url;

    /** Runs before the application context is created, so the class is skipped as a whole without Docker. */
    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(run("docker", "info"), "Docker is not available");
        run("docker", "rm", "-f", CONTAINER);
        started = run("docker", "run", "-d", "--pull", "never", "--name", CONTAINER, "-e", "POSTGRES_PASSWORD=" + PASSWORD,
                "-p", "127.0.0.1::5432", "pgvector/pgvector:0.8.7-pg18-trixie");
        Assumptions.assumeTrue(started, "The pgvector image is not available");
        Process port = new ProcessBuilder("docker", "port", CONTAINER, "5432").start();
        String mapping = new String(port.getInputStream().readAllBytes()).lines().findFirst().orElseThrow().trim();
        url = "jdbc:postgresql://127.0.0.1:" + mapping.substring(mapping.lastIndexOf(':') + 1) + "/postgres";
        // The image restarts the server once after its setup, so two answers in a row are required.
        int answers = 0;
        for (int i = 0; i < 120 && answers < 2; i++) {
            try (var connection = DriverManager.getConnection(url, "postgres", PASSWORD)) {
                answers++;
            } catch (java.sql.SQLException e) {
                answers = 0;
            }
            Thread.sleep(500);
        }
    }

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> PASSWORD);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.placeholders.richJsonType", () -> "JSONB");
    }

    @AfterAll
    static void stop() throws Exception {
        if (started) run("docker", "rm", "-f", CONTAINER);
    }

    private static boolean run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0;
    }

    @BeforeEach
    void setUp() {
        float[] vector = new float[1024];
        vector[0] = 1;
        when(embeddings.embed(anyString())).thenReturn(vector);
        when(embeddings.dimensions()).thenReturn(1024);
        Department department = new Department();
        department.setName("IMS " + System.nanoTime());
        departments.save(department);
        bot = new ChatBot();
        bot.setName("IMS");
        bot.setDepartment(department);
        bot.setRagEnabled(true);
        bots.save(bot);
    }

    private long file(String name, String... chunks) {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setOriginalFilename(name);
        doc.setStoredPath("documents/test/" + name);
        doc.setStatus(KnowledgeDocument.Status.INDEXED);
        doc.setGlobalScope(false);
        doc.setAssignedChatBots(new HashSet<>(Set.of(bot)));
        doc.setChunkCount(chunks.length);
        files.save(doc);
        for (int i = 0; i < chunks.length; i++) {
            db.update("""
                    INSERT INTO vector_store (id, content, metadata, embedding)
                    VALUES (gen_random_uuid(), ?, jsonb_build_object('document_id', ?::text, 'source', ?::text, 'page', ?::int,
                        'chunk_index', ?::int, 'document_scope', 'SCOPED', 'assigned_chatbot_ids', ?::text),
                        ('[1' || repeat(',0', 1023) || ']')::vector)
                    """, chunks[i], doc.getId().toString(), name, i + 1, i, bot.getId().toString());
        }
        catalog.indexed(doc, List.of(new Document("روش اجرایی", java.util.Map.of("page", 1))));
        return doc.getId();
    }

    private List<String> search(boolean history) {
        return vectors.search(bot, "سقف خرید", Set.of(), .6, 20, history).stream().map(Document::getText).toList();
    }

    @Test
    void migrationsAreCompleteAndTheNewColumnsExist() {
        assertThat(db.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE NOT success", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT max(installed_rank) FROM flyway_schema_history", Integer.class)).isGreaterThanOrEqualTo(14);
        assertThat(catalog.types()).containsKeys("IMS_PROCEDURE", "WORK_INSTRUCTION", "FORM", "MANUAL");
    }

    @Test
    void supersededRevisionsLeaveEverySearchAndReturnForHistoryQuestions() {
        long old = file("IMS-PR-201-R2.docx", "سقف خرید پنجاه میلیون", "تایید مدیر مالی");
        assertThat(search(false)).hasSize(2);
        long current = file("IMS-PR-201-R3.docx", "سقف خرید هشتاد میلیون", "تایید مدیر عامل");
        assertThat(files.findById(old).orElseThrow().getValidity()).isEqualTo(Validity.SUPERSEDED);
        assertThat(db.queryForObject("SELECT count(*) FROM vector_store WHERE metadata->>'document_id'=? AND metadata->>'validity'='SUPERSEDED' AND metadata->>'superseded_revision'='2'",
                Integer.class, String.valueOf(old))).isEqualTo(2);
        assertThat(search(false)).containsExactlyInAnyOrder("سقف خرید هشتاد میلیون", "تایید مدیر عامل");
        assertThat(search(true)).hasSize(4);

        // The complete retrieval path, with catalog, full-text and vector search.
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید در IMS-PR-201 چقدر است؟").contextText())
                .contains("هشتاد").doesNotContain("پنجاه");
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید در ویرایش قبلی IMS-PR-201 چقدر بود؟").contextText())
                .contains("پنجاه", "نسخهٔ منسوخ، ویرایش 2").doesNotContain("هشتاد");
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید چقدر است؟").contextText()).contains("هشتاد").doesNotContain("پنجاه");
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید در ویرایش قبلی چقدر بود؟").contextText()).contains("پنجاه");

        documents.setValidity(current, Validity.DRAFT, null, true);
        assertThat(search(false)).containsExactlyInAnyOrder("سقف خرید پنجاه میلیون", "تایید مدیر مالی");
        assertThat(search(true)).hasSize(2);
        documents.deleteDocument(current, null, true);
        documents.deleteDocument(old, null, true);
    }

    /** Every path of retrieval: catalog list and count, document number, full text, vectors, neighbors and identifiers. */
    @Test
    void aLimitedPersonGetsNothingFromOtherCategories() {
        long open = file("IMS-PR-301-R1.docx", "سقف خرید عمومی هفتاد میلیون");
        long secret = file("IMS-PR-302-R1.docx", "سقف خرید محرمانه نود میلیون با شناسه 77889900");
        db.update("INSERT INTO vector_store (id, content, metadata, embedding) VALUES (gen_random_uuid(), 'سقف خرید بدون سند', '{}'::json, ('[1' || repeat(',0', 1023) || ']')::vector)");
        access.saveCategory(null, "عمومی " + bot.getId());
        long category = access.categories().stream().filter(c -> c.name().equals("عمومی " + bot.getId())).findFirst().orElseThrow().id();
        documents.setCategories(open, List.of(category), null, true);
        User person = new User();
        person.setUsername("limited-" + System.nanoTime());
        person.setPassword("x");
        person.setFullName("کاربر محدود");
        people.save(person);
        links.saveMember(bot.getId(), person.getId(), new com.hnp.privatechatbot.dto.DocumentLimit(false, List.of(category), null), "test");
        Set<Long> allowed = access.allowedDocuments(person, bot);
        assertThat(allowed).containsExactly(open);

        for (String question : List.of("سقف خرید چقدر است؟", "سقف خرید در IMS-PR-302 چقدر است؟", "شناسه 77889900 مربوط به چیست؟",
                "لیست روش‌های اجرایی", "تعداد روش‌های اجرایی", "IMS-PR-301 و IMS-PR-302 را مقایسه کن", "سقف خرید محرمانه")) {
            var everything = llm.retrieveRag(bot, List.of(), question);
            var limited = llm.retrieveRag(bot, List.of(), question, allowed);
            assertThat(limited.contextText() + limited.directAnswer() + limited.citations() + limited.withoutSources())
                    .as(question).doesNotContain("نود", "بدون سند", "302-R1", "2 روش");
            assertThat(everything).as(question).isNotNull();
        }
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید چقدر است؟").contextText()).contains("نود", "هفتاد");
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید چقدر است؟", allowed).contextText()).contains("هفتاد");
        assertThat(vectors.search(bot, "سقف خرید", Set.of(), .6, 20, false, Set.of())).isEmpty();
        // One hit must be the permitted one, although other passages are equally close.
        assertThat(vectors.search(bot, "سقف خرید", Set.of(), .6, 1, false, allowed)).extracting(Document::getText).containsExactly("سقف خرید عمومی هفتاد میلیون");

        // A single document works like a category with one document.
        links.saveMember(bot.getId(), person.getId(), new com.hnp.privatechatbot.dto.DocumentLimit(false, null, List.of(secret)), "test");
        assertThat(access.allowedDocuments(person, bot)).containsExactly(secret);
        assertThat(llm.retrieveRag(bot, List.of(), "سقف خرید چقدر است؟", access.allowedDocuments(person, bot)).contextText())
                .contains("نود").doesNotContain("هفتاد");
        assertThat(access.findPeople(people.findByUsername("admin").orElseThrow(), bot.getId(), person.getUsername())).hasSize(1);
        assertThat(links.findDocuments(bot.getId(), "ims ۳۰۲", 20)).hasSize(1);

        db.update("DELETE FROM vector_store WHERE content = 'سقف خرید بدون سند'");
        documents.deleteDocument(open, null, true);
        documents.deleteDocument(secret, null, true);
    }

    /** The index must return every form that the expression accepts, and the plan must not read the whole table. */
    @Test
    void identifiersAreFoundInEveryFormThroughTheIndex() {
        String[] forms = {"۰۹۱۲۱۲۳۴۵۶۷", "0912 123 4567", "0912-1234567", "0912123-4567", "+989121234567", "0098 912 123 4567", "9121234567"};
        String[] others = {"09121234568", "0912 123 45678", "کد 109121234567", "123 و 4567 و 912 جدا", "5".repeat(2_600)};
        long id = file("numbers.docx", java.util.stream.Stream.concat(java.util.Arrays.stream(forms), java.util.Arrays.stream(others)).toArray(String[]::new));
        // Any of the 7 equivalent phone formats may appear in the top-K chunks (vector_store IDs are random UUIDs).
        assertThat(llm.retrieveRag(bot, List.of(), "شماره 09121234567 مال کیست؟").contextText()).containsAnyOf(forms);
        String phone = "(?<![0-9])(?:(?:\\+?98|0098|0)[ -]?)?912[ -]?123[ -]?4567(?![0-9])";
        assertThat(text.search(phone, List.of("912", "123", "4567"), 50, doc -> doc)).extracting(Document::getText).containsExactlyInAnyOrder(forms);
        assertThat(text.search("(?<![0-9])109121234567(?![0-9])", List.of("109121234567"), 50, doc -> doc))
                .extracting(Document::getText).containsExactly("کد 109121234567");
        assertThat(text.search(null, List.of("جدا"), 50, doc -> doc)).hasSize(1);
        assertThat(text.search(null, List.of("numbers"), 50, doc -> doc)).hasSize(12);

        db.execute("SET enable_seqscan = off");
        try {
            assertThat(String.join("\n", db.queryForList("EXPLAIN SELECT id FROM vector_store WHERE numbers @> ARRAY['912']::text[] OR numbers && ARRAY['1','2']::text[]", String.class)))
                    .contains("vector_store_numbers_idx");
            assertThat(String.join("\n", db.queryForList("EXPLAIN SELECT id FROM vector_store WHERE search_text @@ to_tsquery('simple', 'x')", String.class)))
                    .contains("vector_store_text_idx");
        } finally {
            db.execute("RESET enable_seqscan");
        }
        documents.deleteDocument(id, null, true);
    }

    @Test
    void searchInTheAccessListsFoldsPersianLettersAndDigits() {
        long id = links.createRequest(bot.getId(), null, "علي كريمي", "09120001122", null) ? bot.getId() : -1;
        assertThat(links.requests(List.of(id), "PENDING", "علی کریمی ۰۹۱۲", 10, 0)).hasSize(1);
        assertThat(links.requests(List.of(id), "PENDING", "100%", 10, 0)).isEmpty();
        assertThat(links.createRequest(bot.getId(), null, "دیگری", "09120001122", null)).isFalse();
        assertThat(links.lockRequest(links.requests(List.of(id), "PENDING", "", 10, 0).getFirst().id())).isPresent();
    }

    @Test
    void publicChatbotsFollowTheSameRule() {
        bot.setPublicAccess(true);
        bot.setPublicSlug("t-" + System.nanoTime());
        bots.save(bot);
        file("IMS-PR-202-R1.docx", "قدیمی");
        file("IMS-PR-202-R2.docx", "جدید");
        assertThat(search(false)).containsExactly("جدید");
        assertThat(search(true)).containsExactlyInAnyOrder("قدیمی", "جدید");
    }

    @Test
    void theWholeDocumentIsLoadedInReadingOrder() {
        String[] chunks = IntStream.range(0, 12).mapToObj(i -> "قطعه " + i).toArray(String[]::new);
        long id = file("IMS-PR-203-R1.docx", chunks);
        assertThat(text.wholeDocument(id)).extracting(Document::getText).containsExactly(chunks);
        assertThat(text.wholeDocument(-1)).isEmpty();
    }

    @Test
    void parallelPublicAnswersAreCountedExactly() {
        try (var pool = Executors.newFixedThreadPool(8)) {
            CompletableFuture.allOf(IntStream.range(0, 200).mapToObj(i -> CompletableFuture.runAsync(
                    () -> ReflectionTestUtils.invokeMethod(publicChat, "incrementDailyUsage", bot.getId(), 7L), pool))
                    .toArray(CompletableFuture[]::new)).join();
        }
        var row = usage.findByUsageDateAndChatbotId(LocalDate.now(), bot.getId()).orElseThrow();
        assertThat(row.getRequestCount()).isEqualTo(200);
        assertThat(row.getTotalTokens()).isEqualTo(1_400);
    }
}
