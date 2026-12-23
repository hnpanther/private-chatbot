package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.UserService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Account changes apply to a session that already exists. Every test signs in through the real form. */
@SpringBootTest
@Transactional
class CurrentAccessFilterTest {

    @Autowired WebApplicationContext wac;
    @Autowired UserService users;
    @Autowired PasswordEncoder encoder;
    @Autowired LoginAttempts attempts;
    @PersistenceContext EntityManager em;

    private MockMvc mvc;
    private User person;
    private MockHttpSession session;

    @BeforeEach
    void signIn() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        person = new User();
        person.setUsername("revoked_user");
        person.setPassword(encoder.encode("first-pass"));
        person.setFullName("کاربر آزمون");
        person.getRoles().add(role("ROLE_USER"));
        em.persist(person);
        em.flush();
        session = (MockHttpSession) mvc.perform(post("/login").param("username", "revoked_user")
                .param("password", "first-pass").with(csrf())).andExpect(redirectedUrl("/chat")).andReturn().getRequest().getSession();
        mvc.perform(get("/chat").session(session)).andExpect(status().isOk());
    }

    @AfterEach
    void clear() {
        attempts.unlock("revoked_user");
        SecurityContextHolder.clearContext();
    }

    @Test
    void disabledAccountIsSignedOutWithTheNextRequest() throws Exception {
        users.toggleUserEnabled(person.getId());
        em.flush();
        mvc.perform(get("/chat").session(session)).andExpect(redirectedUrl("/login"));
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void scriptsReceiveAClearErrorInsteadOfTheSignInPage() throws Exception {
        users.toggleUserEnabled(person.getId());
        em.flush();
        mvc.perform(get("/api/chat/sessions/search").param("q", "x").session(session))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorMessage").value("دسترسی حساب شما تغییر کرده است. دوباره وارد شوید."));
    }

    @Test
    void deletedAccountNewPasswordAndNewSignInMethodEndTheSession() throws Exception {
        person.setPassword(encoder.encode("second-pass"));
        em.flush();
        mvc.perform(get("/chat").session(session)).andExpect(redirectedUrl("/login"));

        person.setPassword(encoder.encode("first-pass"));
        em.flush();
        signInAgain();
        users.changeLoginType(person.getId(), User.LOGIN_TYPE_AD_ONLY);
        em.flush();
        mvc.perform(get("/chat").session(session)).andExpect(redirectedUrl("/login"));

        users.changeLoginType(person.getId(), User.LOGIN_TYPE_ANY);
        em.flush();
        signInAgain();
        users.deleteUser(person.getId(), "admin");
        mvc.perform(get("/chat").session(session)).andExpect(redirectedUrl("/login"));
    }

    @Test
    void groupChangesApplyWithoutANewSignIn() throws Exception {
        mvc.perform(get("/admin/users").session(session)).andExpect(status().isForbidden());
        person.getRoles().add(role("ROLE_ADMIN"));
        em.flush();
        mvc.perform(get("/admin/users").session(session)).andExpect(status().isOk());
        person.getRoles().removeIf(r -> r.getName().equals("ROLE_ADMIN"));
        em.flush();
        mvc.perform(get("/admin/users").session(session)).andExpect(status().isForbidden());
        assertThat(session.isInvalid()).isFalse();
    }

    /** The end of a stream must see the permissions of its start, even when the account was disabled meanwhile. */
    @Test
    void endOfAStreamKeepsTheCheckedPermissions() throws Exception {
        CurrentAccessFilter filter = new CurrentAccessFilter(users);
        UserPrincipal old = new UserPrincipal(person.getId(), person.getUsername(), person.getPassword(), true, 0, List.of());
        var signedIn = new UsernamePasswordAuthenticationToken(old, null, List.of());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat/stream");
        SecurityContextHolder.getContext().setAuthentication(signedIn);
        filter.doFilter(request, new MockHttpServletResponse(), (q, r) -> assertUserRole());

        users.toggleUserEnabled(person.getId());
        em.flush();
        SecurityContextHolder.clearContext();
        SecurityContextHolder.getContext().setAuthentication(signedIn);
        request.setDispatcherType(DispatcherType.ASYNC);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (q, r) -> assertUserRole());
        assertThat(response.getStatus()).isEqualTo(200);
    }

    /** The own session continues with the new password, and every other session of the account ends. */
    @Test
    void ownPasswordChangeKeepsOnlyThisSession() throws Exception {
        MockHttpSession other = session;
        signInAgain();
        change("first-pass", "second-pass", "second-pass").andExpect(flash().attributeExists("successMsg"));
        em.flush();
        assertThat(encoder.matches("second-pass", person.getPassword())).isTrue();
        mvc.perform(get("/chat").session(session)).andExpect(status().isOk());
        mvc.perform(get("/chat").session(other)).andExpect(redirectedUrl("/login"));
    }

    @Test
    void passwordChangeRefusesWeakRepeatedAndDirectoryPasswords() throws Exception {
        String before = person.getPassword();
        change("first-pass", "second-pass", "different").andExpect(flash().attribute("errorMsg", "رمز جدید و تکرار آن یکسان نیستند."));
        for (String weak : List.of("short", "          ".substring(0, 9), "first-pass", "Revoked_User", "ر".repeat(37))) {
            change("first-pass", weak, weak).andExpect(flash().attributeExists("errorMsg"));
        }
        users.changeLoginType(person.getId(), User.LOGIN_TYPE_AD_ONLY);
        em.flush();
        assertThatThrownBy(() -> users.changeOwnPassword("revoked_user", "first-pass", "second-pass"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(person.getPassword()).isEqualTo(before);
        mvc.perform(post("/account/password").session(session)).andExpect(status().isForbidden());
    }

    /** The menu entry and the form exist only for an account that has a local password. */
    @Test
    void directoryAccountIsNotOfferedAPasswordChange() throws Exception {
        assertThat(page("/chat")).contains("/account/password");
        assertThat(page("/account/password")).contains("name=\"newPassword\"");

        person.setLoginType(User.LOGIN_TYPE_AD_ONLY);
        em.flush();
        UserPrincipal directory = users.currentPrincipal(person.getId()).orElseThrow();
        session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT", new org.springframework.security.core.context.SecurityContextImpl(
                new UsernamePasswordAuthenticationToken(directory, null, directory.getAuthorities())));
        assertThat(page("/chat")).doesNotContain("/account/password");
        assertThat(page("/account/password")).contains("دامنهٔ سازمان").doesNotContain("name=\"newPassword\"");
        change("first-pass", "second-pass", "second-pass").andExpect(flash().attributeExists("errorMsg"));
        assertThat(encoder.matches("first-pass", person.getPassword())).isTrue();
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(path).session(session)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    /** An open session must not become a way to guess the password. */
    @Test
    void wrongCurrentPasswordsLockTheAccount() throws Exception {
        for (int i = 0; i < 5; i++) {
            change("wrong", "second-pass", "second-pass").andExpect(flash().attribute("errorMsg", "رمز فعلی درست نیست."));
        }
        assertThat(attempts.isLocked("revoked_user")).isTrue();
        change("first-pass", "second-pass", "second-pass").andExpect(flash().attributeExists("errorMsg"));
        assertThat(encoder.matches("first-pass", person.getPassword())).isTrue();
    }

    @Test
    void unknownChatPagesAreNotFound() throws Exception {
        mvc.perform(get("/chat/999999").session(session)).andExpect(status().isNotFound());
    }

    private ResultActions change(String current, String replacement, String confirmation) throws Exception {
        return mvc.perform(post("/account/password").session(session).with(csrf()).param("currentPassword", current)
                .param("newPassword", replacement).param("confirmPassword", confirmation))
                .andExpect(redirectedUrl("/account/password"));
    }

    private static void assertUserRole() {
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .extracting(Object::toString).contains("ROLE_USER");
    }

    private void signInAgain() throws Exception {
        session = (MockHttpSession) mvc.perform(post("/login").param("username", "revoked_user")
                .param("password", "first-pass").with(csrf())).andExpect(redirectedUrl("/chat")).andReturn().getRequest().getSession();
    }

    private Role role(String name) {
        return em.createQuery("select r from Role r where r.name = :name", Role.class).setParameter("name", name).getSingleResult();
    }
}
