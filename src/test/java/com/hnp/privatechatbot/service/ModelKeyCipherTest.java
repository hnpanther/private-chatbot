package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.PublicChatUsageRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Encrypted model keys, and the daily counters of public chatbots, on the migrated schema. */
@SpringBootTest(properties = "app.llm.key-encryption-key=test-model-key-master")
@DirtiesContext
class ModelKeyCipherTest {
    @Autowired ModelKeyCipher cipher;
    @Autowired AdminService admin;
    @Autowired LlmService llm;
    @Autowired ChatBotRepository bots;
    @Autowired DepartmentRepository departments;
    @Autowired PublicChatService publicChat;
    @Autowired PublicChatUsageRepository usage;

    private ChatBot bot(String key) {
        ChatBot bot = new ChatBot();
        bot.setName("کلید " + System.nanoTime());
        Department department = new Department();
        department.setName(bot.getName());
        bot.setDepartment(departments.save(department));
        bot.setLlmProvider(ChatBot.LlmProvider.OPENAI_COMPATIBLE);
        bot.setLlmBaseUrl("http://127.0.0.1:1/v1");
        bot.setLlmModel("m");
        bot.setLlmApiKey(key);
        return bot;
    }

    private String stored(ChatBot bot) {
        return bots.findById(bot.getId()).orElseThrow().getLlmApiKey();
    }

    @Test
    void savedKeysAreEncryptedOnceAndStillUsable() {
        ChatBot saved = admin.saveChatBot(bot("apikey secret-123"));
        String first = stored(saved);
        assertThat(first).startsWith("enc:v1:").doesNotContain("secret");
        assertThat(cipher.decrypt(first)).isEqualTo("apikey secret-123");
        // An edit with a blank field passes the stored value through.
        admin.saveChatBot(bots.findById(saved.getId()).orElseThrow());
        assertThat(stored(saved)).isEqualTo(first);
        assertThat((Object) ReflectionTestUtils.invokeMethod(llm, "buildOpenAiClient", saved)).isNotNull();
        assertThat(stored(admin.saveChatBot(bot("x".repeat(500))))).hasSizeLessThan(2_000);
        assertThat(stored(admin.saveChatBot(bot(null)))).isNull();
    }

    @Test
    void keysFromBeforeAreEncryptedAtTheStartAndASecondRunChangesNothing() {
        ChatBot old = bots.save(bot("plain-old-key"));
        cipher.encryptExisting();
        String encrypted = stored(old);
        assertThat(encrypted).startsWith("enc:v1:");
        cipher.encryptExisting();
        assertThat(stored(old)).isEqualTo(encrypted);
        assertThat(cipher.decrypt(encrypted)).isEqualTo("plain-old-key");
    }

    @Test
    void aLostKeyIsReportedAndNeverReplacedByTheGlobalKey() {
        ChatBot saved = admin.saveChatBot(bot("secret"));
        for (String other : new String[]{"another", ""}) {
            var lost = new ModelKeyCipher(bots, other);
            assertThatThrownBy(() -> lost.decrypt(stored(saved))).hasMessageContaining("APP_MODEL_KEY_ENCRYPTION_KEY");
            lost.encryptExisting();
            ReflectionTestUtils.setField(llm, "modelKeys", lost);
            try {
                assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(llm, "buildOpenAiClient", saved))
                        .isInstanceOf(IllegalStateException.class);
            } finally {
                ReflectionTestUtils.setField(llm, "modelKeys", cipher);
            }
        }
        assertThat(cipher.decrypt(stored(saved))).isEqualTo("secret");
        // Without an environment key nothing changes for existing installations.
        assertThat(new ModelKeyCipher(bots, " ").encrypt("typed")).isEqualTo("typed");
        assertThat(new ModelKeyCipher(bots, " ").decrypt("typed")).isEqualTo("typed");
    }

    @Test
    void parallelPublicAnswersAreCountedExactly() {
        ChatBot saved = admin.saveChatBot(bot(null));
        try (var pool = Executors.newFixedThreadPool(8)) {
            CompletableFuture.allOf(IntStream.range(0, 200).mapToObj(i -> CompletableFuture.runAsync(
                    () -> ReflectionTestUtils.invokeMethod(publicChat, "incrementDailyUsage", saved.getId(), 7L), pool))
                    .toArray(CompletableFuture[]::new)).join();
        }
        var row = usage.findByUsageDateAndChatbotId(LocalDate.now(), saved.getId()).orElseThrow();
        assertThat(row.getRequestCount()).isEqualTo(200);
        assertThat(row.getTotalTokens()).isEqualTo(1_400);
    }
}
