package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/** A single JDBC connection must support overlapping model calls from independent users. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.datasource.hikari.maximum-pool-size=2")
class ChatConcurrencyTest {

    @Autowired DataSource dataSource;
    @Autowired ChatService chatService;
    @Autowired ChatBotRepository bots;
    @Autowired DepartmentRepository departments;
    @Autowired UserRepository users;
    @Autowired com.hnp.privatechatbot.repository.RoleRepository roles;
    @Autowired ChatMessageRepository messages;
    @MockitoBean LlmService llm;

    @Test
    void parallelTurnsReleaseJdbcBeforeRetrievalAndInference() throws Exception {
        Department department = new Department();
        department.setName("Concurrency");
        Department saved = departments.save(department);
        ChatBot bot = new ChatBot();
        bot.setDepartment(saved);
        bot.setName("Test assistant");
        Long botId = bots.save(bot).getId();

        // Each mocked provider call must be reached before any response is returned.
        int callers = 4;
        CyclicBarrier inference = new CyclicBarrier(callers);
        when(llm.retrieveRag(any(), anyList(), anyString())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return LlmService.RagRetrievalResult.empty();
        });
        when(llm.chatWithRag(any(), anyList(), anyString(), any(), isNull())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            inference.await(10, TimeUnit.SECONDS);
            return "Reply " + invocation.getArgument(2, String.class);
        });
        // Flyway needs two connections during bootstrap. Hold one after startup so all
        // four callers have to share the one remaining connection.
        try (var reserved = dataSource.getConnection();
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<ChatService.ChatResult>>();
            for (int i = 0; i < callers; i++) {
                User user = new User();
                user.setUsername("caller" + i);
                user.setFullName("Caller " + i);
                user.setPassword("unused");
        user.setRoles(new java.util.HashSet<>(Set.of(roles.findByName("ROLE_USER").orElseThrow())));
                user.setDepartments(Set.of(saved));
                User caller = users.save(user);
                results.add(workers.submit(() -> chatService.sendMessage(caller, botId, null, caller.getUsername())));
            }
            for (int i = 0; i < callers; i++) {
                assertThat(results.get(i).get(15, TimeUnit.SECONDS).answer()).isEqualTo("Reply caller" + i);
            }
        }
        assertThat(messages.findAll()).filteredOn(m -> m.getContent().contains("caller")).hasSize(2 * callers);
    }

    /** Round-trip actual Hibernate JSON mappings after Flyway creates the common schema. */
    @Test
    void persistsRichReplyAlongsideOriginalMarkdown() {
        Department department = new Department();
        department.setName("Rich output");
        department = departments.save(department);
        ChatBot bot = new ChatBot();
        bot.setDepartment(department);
        bot.setName("Reports");
        bot.setChartsEnabled(false);
        bot = bots.save(bot);
        User user = new User();
        user.setUsername("report-reader");
        user.setFullName("Report Reader");
        user.setPassword("unused");
        user.setRoles(new java.util.HashSet<>(Set.of(roles.findByName("ROLE_USER").orElseThrow())));
        user.setDepartments(Set.of(department));
        user = users.save(user);
        String markdown = """
                Report
                ```table
                {"columns":["ماه"],"rows":[["دی"]]}
                ```""";
        when(llm.retrieveRag(any(), anyList(), anyString())).thenReturn(LlmService.RagRetrievalResult.empty());
        when(llm.chatWithRag(any(), anyList(), anyString(), any(), isNull())).thenReturn(markdown);
        var result = chatService.sendMessage(user, bot.getId(), null, "table");
        assertThat(result.blocks()).hasSize(1);
        var session = chatService.getSession(result.sessionId(), user);
        assertThat(session.getChatBot().isChartsEnabled()).isFalse();
        var history = chatService.getSessionMessages(session);
        assertThat(history.getFirst().getRichBlocks()).isNull();
        assertThat(history.getLast().getContent()).isEqualTo(markdown);
        assertThat(history.getLast().getRichBlocks()).isEqualTo(RichReply.serialize(result.blocks()));
    }

    @Test
    void admissionBoundsNewTurnsAndReleasesCompletedSessionsExactlyOnce() {
        var capacity = new ChatCapacity(2);
        var first = capacity.tryAcquire(1L, null);
        assertThat(first.bind(10L)).isTrue();
        assertThat(capacity.tryAcquire(1L, 10L)).isNull();
        try (var second = capacity.tryAcquire(2L, 20L)) {
            assertThat(second).isNotNull();
            assertThat(capacity.tryAcquire(3L, null)).isNull();
            first.close();
            first.close();
            try (var retry = capacity.tryAcquire(1L, 10L)) {
                assertThat(retry).isNotNull();
                assertThat(capacity.tryAcquire(3L, null)).isNull();
            }
        }
    }
}
