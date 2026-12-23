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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
