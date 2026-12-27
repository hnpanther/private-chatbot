package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.service.*;
import com.hnp.privatechatbot.util.OutboundAddress;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Rules added after the security review in issue.md: rights of user managers, outgoing addresses and safe failures. */
@SpringBootTest
@Transactional
class SecurityReviewTest {

    @Autowired WebApplicationContext wac;
    @Autowired UserService users;
    @Autowired AdminService admin;
    @Autowired ChatService chat;
    @Autowired KnowledgeDocumentService documents;
    @PersistenceContext EntityManager em;

    private MockMvc mvc;
    private Role basic;
    private Role managers;
    private User manager;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        basic = role("ROLE_USER");
        managers = group("REVIEW_MANAGERS", Permission.CHAT_USE, Permission.ADMIN_MANAGE_USERS);
        manager = account("review_manager", managers);
    }

    private Role role(String name) {
        return em.createQuery("select r from Role r where r.name = :n", Role.class).setParameter("n", name).getSingleResult();
    }

    private Role group(String name, Permission... permissions) {
        Role role = new Role();
        role.setName(name);
        role.setPermissions(EnumSet.copyOf(List.of(permissions)));
        em.persist(role);
        return role;
    }

    private User account(String name, Role... roles) {
        User user = new User();
        user.setUsername(name);
        user.setPassword("x");
        user.setFullName(name);
        user.getRoles().addAll(List.of(roles));
        em.persist(user);
        em.flush();
        return user;
    }

    private static UserCreateRequest form(String name, String password, Role... roles) {
        UserCreateRequest form = new UserCreateRequest();
        form.setUsername(name);
        form.setPassword(password);
        form.setFullName("نام");
        form.setRoleIds(java.util.Arrays.stream(roles).map(Role::getId).collect(java.util.stream.Collectors.toSet()));
        return form;
    }

    @Test
    void aUserManagerCannotReachMoreRightsThanTheirOwn() {
        Role full = role("ROLE_ADMIN");
        Role auditors = group("REVIEW_AUDITORS", Permission.ADMIN_AUDIT_CHATS);
        User boss = account("review_boss", full);
        User auditor = account("review_auditor", auditors);
        User plain = account("review_plain", basic);

        for (Role higher : List.of(full, auditors)) {
            assertThatThrownBy(() -> users.createUser(form("review_new", "long-password", higher), "review_manager"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> users.updateUser(plain.getId(), form(null, null, higher), "review_manager"))
                    .isInstanceOf(IllegalStateException.class);
        }
        // A new password for a stronger account would hand over its rights.
        for (User stronger : List.of(boss, auditor)) {
            assertThatThrownBy(() -> users.updateUser(stronger.getId(), form(null, "taken-over-1", basic), "review_manager"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> users.toggleUserEnabled(stronger.getId(), "review_manager")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> users.deleteUser(stronger.getId(), "review_manager")).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> users.updateUser(manager.getId(), form(null, null, managers, full), "review_manager"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> users.toggleUserEnabled(manager.getId(), "review_manager")).isInstanceOf(IllegalStateException.class);

        // Ordinary work and the full administrator are not affected.
        assertThat(users.createUser(form("review_new", "long-password", basic), "review_manager").getRoles()).containsExactly(basic);
        users.updateUser(plain.getId(), form(null, "another-pass", basic, managers), "review_manager");
        users.toggleUserEnabled(plain.getId(), "review_manager");
        users.updateUser(plain.getId(), form(null, null, auditors), "review_boss");
        assertThat(plain.getRoles()).containsExactly(auditors);
    }

    @Test
    void groupsAreEditedOnlyByTheFullAdministrator() throws Exception {
        var limited = user("review_manager").authorities(
                new org.springframework.security.core.authority.SimpleGrantedAuthority("PERM_ADMIN_MANAGE_USERS"));
        mvc.perform(get("/admin/users").with(limited)).andExpect(status().isOk());
        mvc.perform(get("/admin/roles").with(limited)).andExpect(status().isForbidden());
        mvc.perform(post("/admin/roles/save").with(limited).with(csrf()).param("displayName", "x")).andExpect(status().isForbidden());
    }

    @Test
    void passwordsAndTokenLimitsFollowOneRule() {
        assertThatThrownBy(() -> users.createUser(form("review_new", "seven77", basic))).isInstanceOf(IllegalArgumentException.class);
        User plain = account("review_plain", basic);
        assertThatThrownBy(() -> users.updateUser(plain.getId(), form(null, "ر".repeat(40), basic))).isInstanceOf(IllegalArgumentException.class);
        UserCreateRequest negative = form(null, null, basic);
        negative.setDailyTokenLimit(-50L);
        assertThatThrownBy(() -> users.updateUser(plain.getId(), negative)).isInstanceOf(IllegalArgumentException.class);
        negative.setDailyTokenLimit(-1L);
        assertThat(users.updateUser(plain.getId(), negative).getDailyTokenLimit()).isEqualTo(-1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///etc/passwd", "http://user:pass@models.local/v1", "http://169.254.169.254/latest",
            "http://0.0.0.0:8000/v1", "http://[fe80::1]/v1", "models.local:8000", "not a url"})
    void unsafeModelServersAreRefused(String address) {
        assertThatThrownBy(() -> OutboundAddress.requireModelServer(address, "")).isInstanceOf(IllegalArgumentException.class);
        ChatBot bot = new ChatBot();
        bot.setName("ربات");
        bot.setLlmBaseUrl(address);
        assertThatThrownBy(() -> admin.saveChatBot(bot)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void internalModelServersStayUsableAndCanBeListed() {
        for (String address : List.of("http://localhost:11434", "http://127.0.0.1:8000/v1", "http://10.0.0.5:8000/v1", "")) {
            assertThatCode(() -> OutboundAddress.requireModelServer(address, null)).doesNotThrowAnyException();
        }
        assertThatCode(() -> OutboundAddress.requireModelServer("http://10.0.0.5:8000/v1", "10.0.0.5, gpu.local")).doesNotThrowAnyException();
        assertThatThrownBy(() -> OutboundAddress.requireModelServer("http://10.0.0.6/v1", "10.0.0.5")).hasMessageContaining("LLM_ALLOWED_HOSTS");
        assertThat(OutboundAddress.sameServer("https://API.local/v1", "https://api.local:443/v2")).isTrue();
        assertThat(OutboundAddress.sameServer("http://api.local/v1", "https://api.local/v1")).isFalse();
        assertThat(OutboundAddress.sameServer("http://api.local:8000", "http://api.local:9000")).isFalse();
    }

    @Test
    void advancedToolsDisabledBotsAndMissingChatPermissionAreCheckedOnTheServer() {
        Department unit = new Department();
        unit.setName("واحد بازبینی");
        em.persist(unit);
        ChatBot bot = new ChatBot();
        bot.setName("ربات بازبینی");
        bot.setDepartment(unit);
        em.persist(bot);
        User person = account("review_person", basic);
        person.getDepartments().add(unit);
        ChatSession session = chat.createSession(person, bot.getId());

        assertThatThrownBy(() -> chat.renameSession(session.getId(), person, "x")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> chat.togglePinSession(session.getId(), person)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> chat.exportSessionMarkdown(session.getId(), person, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> chat.prepareStreamingTurn(person, bot.getId(), session.getId(), "سلام", true)).isInstanceOf(SecurityException.class);

        person.getRoles().clear();
        assertThatThrownBy(() -> chat.createSession(person, bot.getId())).isInstanceOf(SecurityException.class);
        person.getRoles().add(basic);
        bot.setActive(false);
        assertThatThrownBy(() -> chat.createSession(person, bot.getId())).isInstanceOf(SecurityException.class);
    }

    @Test
    void sharedDocumentsAreChangedOnlyByTheFullAdministrator() {
        Department unit = new Department();
        unit.setName("واحد بازبینی");
        em.persist(unit);
        User chief = account("review_chief", role("ROLE_DEPT_ADMIN"));
        chief.getDepartments().add(unit);
        KnowledgeDocument shared = new KnowledgeDocument();
        shared.setOriginalFilename("shared.pdf");
        shared.setStoredPath("documents/x/shared.pdf");
        shared.setDepartment(unit);
        shared.setGlobalScope(true);
        em.persist(shared);
        em.flush();
        assertThatThrownBy(() -> documents.updateAssignments(shared.getId(), false, List.of(), chief, false)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> documents.controlJob(shared.getId(), "pause", chief, false)).isInstanceOf(SecurityException.class);
        assertThat(shared.isGlobalScope()).isTrue();
    }

    /** Whether the account needs a code is unknown when its row cannot be read, so the sign-in must not succeed. */
    @Test
    void signInFailsClosedWhenTheAccountCannotBeRead() throws Exception {
        OtpAwareAuthenticationSuccessHandler handler = new OtpAwareAuthenticationSuccessHandler(users, wac.getBean(OtpAuthService.class));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        MockHttpServletResponse response = new MockHttpServletResponse();
        var signedIn = new UsernamePasswordAuthenticationToken("nobody_here", null, List.of());
        SecurityContextHolder.getContext().setAuthentication(signedIn);
        request.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, SecurityContextHolder.getContext());
        handler.onAuthenticationSuccess(request, response, signedIn);
        assertThat(response.getRedirectedUrl()).isEqualTo("/login?otpError=unavailable");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(request.getSession().getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).isNull();
    }

    @Test
    void apiKeysAreReadOnlyByTheExternalApiAndTheSwitchClosesIt() throws Exception {
        ApiKeyService keys = mock(ApiKeyService.class);
        var off = new ApiKeyAuthenticationFilter(keys, false);
        MockHttpServletResponse response = new MockHttpServletResponse();
        off.doFilter(new MockHttpServletRequest("GET", "/api/v1/external/documents"), response, (q, r) -> fail("must not continue"));
        assertThat(response.getStatus()).isEqualTo(404);

        MockHttpServletRequest page = new MockHttpServletRequest("GET", "/chat");
        page.addHeader("Authorization", "Bearer pck_x_y");
        boolean[] continued = new boolean[1];
        new ApiKeyAuthenticationFilter(keys, true).doFilter(page, new MockHttpServletResponse(), (q, r) -> continued[0] = true);
        assertThat(continued[0]).isTrue();
        org.mockito.Mockito.verifyNoInteractions(keys);
    }

    @Test
    void aFloodOfNamesNeitherFillsTheMemoryNorReleasesALockedAccount() {
        var limits = new com.hnp.privatechatbot.config.AuthProperties(null,
                new com.hnp.privatechatbot.config.AuthProperties.Lockout(3, 15));
        LoginAttempts attempts = new LoginAttempts(Clock.systemUTC(), limits);
        for (int i = 0; i < 3; i++) attempts.failed("victim", "10.0.0.1");
        assertThat(attempts.isLocked("victim")).isTrue();
        long start = System.nanoTime();
        for (int i = 0; i < 50_000; i++) attempts.failed("name" + i, "10.0.0.2");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(attempts.isLocked("victim")).isTrue();
        assertThat(attempts.current()).hasSizeLessThanOrEqualTo(LoginAttempts.REMEMBERED + 1);
        attempts.failed("n".repeat(5_000), "10.0.0.2");
        assertThat(attempts.entryFor("n".repeat(5_000))).isNull();
    }
}
