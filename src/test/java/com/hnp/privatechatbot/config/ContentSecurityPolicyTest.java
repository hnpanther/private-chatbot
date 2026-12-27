package com.hnp.privatechatbot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The policy is enforced, and no page contains code that it would silently block. */
@SpringBootTest
class ContentSecurityPolicyTest {

    private static final Path RESOURCES = Path.of("src/main/resources");
    private static final Pattern INLINE_HANDLER = Pattern.compile("<[^<>]*?\\s(?:th:)?on[a-z]+\\s*=\\s*[\"']");
    private static final Pattern SCRIPT = Pattern.compile("<script\\b([^>]*)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION = Pattern.compile("data-(?:click|change|input|submit)=\"(\\w+)\"");

    @Autowired WebApplicationContext wac;
    @Autowired UserService userService;
    @Autowired DepartmentRepository departments;
    @Autowired ChatBotRepository bots;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/login", "/chat", "/account/password", "/admin", "/admin/users", "/admin/departments", "/admin/chatbots",
            "/admin/documents", "/admin/roles", "/admin/settings", "/admin/chats", "/admin/attachments",
            "/admin/api-keys", "/admin/feedback", "/admin/documents/types", "/admin/documents/categories", "/admin/access", "/admin/reports", "/admin/reports/new", "/admin/reports/runs"})
    void everyPageIsServedWithTheEnforcedPolicyAndNoInlineCode(String path) throws Exception {
        var request = path.equals("/login") ? get(path) : get(path).with(user(admin()));
        String html = mvc.perform(request).andExpect(status().isOk())
                .andExpect(header().stringValues("Content-Security-Policy", SecurityConfig.CONTENT_SECURITY_POLICY))
                .andExpect(header().stringValues("X-Frame-Options", "DENY"))
                .andExpect(header().doesNotExist("Content-Security-Policy-Report-Only"))
                .andReturn().getResponse().getContentAsString();
        assertNoInlineCode(path, html);
    }

    /** Thymeleaf leaves out a data attribute with an empty value, so an unguarded call stops the whole action. */
    @Test
    void listsInDataAttributesMayBeMissing() throws Exception {
        try (Stream<Path> scripts = Files.walk(RESOURCES.resolve("static/js"))) {
            for (Path script : scripts.filter(p -> p.toString().endsWith(".js") && !p.toString().contains("vendor")).toList()) {
                assertThat(Files.readString(script)).as(script.toString()).doesNotContainPattern("dataset\\.\\w+\\.split\\(");
            }
        }
    }

    @Test
    void scriptsAreLimitedToOwnFiles() {
        assertThat(SecurityConfig.CONTENT_SECURITY_POLICY).contains("script-src 'self';", "object-src 'none'")
                .doesNotContain("unsafe-eval", "http", "*");
        assertThat(SecurityConfig.CONTENT_SECURITY_POLICY.replace("style-src 'self' 'unsafe-inline'", ""))
                .doesNotContain("unsafe-inline");
    }

    /** The Mermaid frame runs model text, so it gets an opaque origin and may be embedded only by this application. */
    @Test
    void diagramFrameHasItsOwnStricterPolicy() throws Exception {
        String html = mvc.perform(get(SecurityConfig.DIAGRAM_FRAME)).andExpect(status().isOk())
                .andExpect(header().stringValues("Content-Security-Policy", SecurityConfig.DIAGRAM_FRAME_POLICY))
                .andExpect(header().stringValues("X-Frame-Options", "SAMEORIGIN"))
                .andReturn().getResponse().getContentAsString();
        assertNoInlineCode("diagram frame", html);
        assertThat(SecurityConfig.DIAGRAM_FRAME_POLICY).contains("default-src 'none'", "sandbox allow-scripts")
                .doesNotContain("allow-same-origin", "connect-src");
        assertThat(Files.readString(RESOURCES.resolve("static/js/rich-reply.js")))
                .contains("'" + SecurityConfig.DIAGRAM_FRAME + "'", "setAttribute('sandbox','allow-scripts')")
                .doesNotContain("srcdoc");
    }

    /** Untrusted-looking values must neither close the data block nor break its JSON. */
    @Test
    void chatConfigStaysValidJson() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Department department = new Department();
        department.setName("CSP " + tag);
        department = departments.save(department);
        ChatBot bot = new ChatBot();
        bot.setName("CSP bot " + tag);
        bot.setIcon("bi'\"\\</script><b>&");
        bot.setDepartment(department);
        bot = bots.save(bot);

        String html = mvc.perform(get("/chat/" + bot.getId()).with(user(admin()))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertNoInlineCode("chat", html);
        int start = html.indexOf('>', html.indexOf("id=\"chatConfig\"")) + 1;
        var config = new ObjectMapper().readTree(html.substring(start, html.indexOf("</script>", start)));
        assertThat(config.get("selectedBotId").asLong()).isEqualTo(bot.getId());
        assertThat(config.get("selectedBotIcon").asText()).isEqualTo(bot.getIcon());
        assertThat(config.get("activeSessionId").isNull()).isTrue();
        assertThat(config.get("csrfToken").asText()).isNotBlank();
        assertThat(config.get("attachmentExtensions").isArray()).isTrue();
    }

    /** Scans the sources too, because conditional fragments are not rendered above. */
    @Test
    void sourcesHaveNoInlineCodeAndEveryActionIsRegistered() throws IOException {
        Set<String> used = new TreeSet<>();
        StringBuilder registered = new StringBuilder();
        for (Path file : sources()) {
            String text = Files.readString(file);
            assertThat(INLINE_HANDLER.matcher(text).results().map(m -> m.group()).toList()).as(file.toString()).isEmpty();
            if (file.toString().endsWith(".html")) assertNoInlineCode(file.toString(), text);
            ACTION.matcher(text).results().forEach(m -> used.add(m.group(1)));
            Pattern.compile("actions\\(\\{(.*?)}\\);", Pattern.DOTALL).matcher(text).results()
                    .forEach(m -> registered.append(m.group(1)).append('\n'));
        }
        assertThat(used).isNotEmpty().allSatisfy(name ->
                assertThat(registered).containsPattern("\\b" + name + "\\b"));
    }

    private static void assertNoInlineCode(String name, String html) {
        assertThat(INLINE_HANDLER.matcher(html).results().map(m -> m.group()).toList()).as(name).isEmpty();
        assertThat(html).as(name).doesNotContainIgnoringCase("javascript:");
        SCRIPT.matcher(html).results().map(m -> m.group(1)).forEach(attributes -> assertThat(attributes).as(name)
                .containsPattern("\\bsrc=|th:replace=|type=\"application/json\""));
    }

    private static Set<Path> sources() throws IOException {
        Set<Path> files = new TreeSet<>();
        try (Stream<Path> html = Files.walk(RESOURCES.resolve("templates"));
             Stream<Path> js = Files.walk(RESOURCES.resolve("static/js"))) {
            html.filter(p -> p.toString().endsWith(".html")).forEach(files::add);
            js.filter(p -> p.toString().endsWith(".js") && !p.toString().contains("vendor")).forEach(files::add);
        }
        return new HashSet<>(files);
    }

    private UserDetails admin() {
        return userService.loadUserByUsername("admin");
    }
}
