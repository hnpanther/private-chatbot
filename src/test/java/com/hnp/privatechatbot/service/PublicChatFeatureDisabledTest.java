package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies the deployment-level fail-closed kill switch ({@code app.public-chat.enabled=false}, default):
 * when disabled, no public chatbot is reachable and even {@code ROLE_ADMIN} cannot enable one.
 */
@SpringBootTest
class PublicChatFeatureDisabledTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private DepartmentRepository departmentRepository;

    @Autowired
    private ChatBotRepository chatBotRepository;

    @Autowired
    private AppSettingService appSettingService;

    private MockMvc mockMvc;
    private Department dept;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        dept = departmentRepository.findAll().stream().findFirst().orElseGet(() -> {
            Department d = new Department();
            d.setName("Disabled Public Test Dept");
            return departmentRepository.save(d);
        });
    }

    @Test
    void defaultDeploymentConfigDisablesPublicChatForVisitorsAndAdminsAlike() throws Exception {
        assertThat(appSettingService.isPublicChatFeatureAllowed()).isFalse();
        assertThat(appSettingService.getPublicChatSettings().enabled()).isFalse();

        // Even if a database row already has publicAccess=true, public endpoints strictly return 404
        ChatBot bot = chatBotRepository.findByPublicSlugIgnoreCase("forced-public-bot").orElseGet(() -> {
            ChatBot b = new ChatBot();
            b.setName("Forced Public Bot");
            b.setDepartment(dept);
            b.setActive(true);
            b.setPublicAccess(true);
            b.setPublicSlug("forced-public-bot");
            return chatBotRepository.save(b);
        });
        assertThat(bot.isPublicAccess()).isTrue();

        mockMvc.perform(get("/public/chat/forced-public-bot"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/public/chat/forced-public-bot/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"سلام\"}"))
                .andExpect(status().isNotFound());

        // Even ROLE_ADMIN cannot enable global public settings via POST /admin/settings/public-chat
        mockMvc.perform(post("/admin/settings/public-chat")
                        .with(user("admin").roles("ADMIN"))
                        .with(csrf())
                        .param("publicEnabled", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));
        assertThat(appSettingService.getPublicChatSettings().enabled()).isFalse();

        // Even ROLE_ADMIN cannot create/save a chatbot with publicAccess=true
        mockMvc.perform(post("/admin/chatbots/save")
                        .with(user("admin").roles("ADMIN"))
                        .with(csrf())
                        .param("name", "Blocked Public Creation")
                        .param("departmentId", String.valueOf(dept.getId()))
                        .param("publicAccess", "true")
                        .param("publicSlug", "blocked-public-creation"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));
        assertThat(chatBotRepository.findByPublicSlugIgnoreCase("blocked-public-creation")).isEmpty();
    }
}
