package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.service.OtpWebhookClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OWASP Top 10 security hardening regression suite verifying:
 * <ul>
 *   <li>A01 / CSRF: Cookie-authenticated {@code /api/chat/**} mutations require a valid CSRF token</li>
 *   <li>A03 / SQLi: Injection payloads in search/filter parameters are safely parameterized (zero 500s)</li>
 *   <li>A05 / Headers: Strict CSP, X-Frame-Options, X-Content-Type-Options, Referrer-Policy, Permissions-Policy</li>
 *   <li>A10 / SSRF: OTP webhook rejects embedded credentials, link-local/metadata IPs, and untrusted plain HTTP</li>
 * </ul>
 */
@SpringBootTest
class OwaspSecurityHardeningTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private OtpWebhookClient otpWebhookClient;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void authenticatedChatApiMutationsRequireCsrfToken() throws Exception {
        // Missing CSRF token on cookie-authenticated /api/chat/** mutation MUST be rejected with 403
        mockMvc.perform(delete("/api/chat/session/999999")
                        .with(user("admin").roles("ADMIN")))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/chat/send")
                        .with(user("admin").roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chatbotId\":1,\"message\":\"test\"}"))
                .andExpect(status().isForbidden());

        // With valid CSRF token, request passes Spring Security CSRF filter into the controller
        mockMvc.perform(post("/api/chat/send")
                        .with(user("admin").roles("ADMIN"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chatbotId\":999999,\"message\":\"test\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void securityHeadersAreEnforcedOnHtmlPages() throws Exception {
        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(header().exists("Content-Security-Policy"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "same-origin"))
                .andExpect(header().string("Permissions-Policy",
                        "camera=(), microphone=(), geolocation=(), payment=(), usb=()"));
    }

    @Test
    void sqlInjectionPayloadsInSearchEndpointsAreSafelyParameterized() throws Exception {
        String sqli = "' OR '1'='1'; DROP TABLE users; --";
        mockMvc.perform(get("/admin/users")
                        .with(user("admin").roles("ADMIN"))
                        .param("q", sqli))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/chat/sessions/search")
                        .with(user("admin").roles("ADMIN"))
                        .param("q", sqli))
                .andExpect(status().isOk());

        // Semicolon in path is rejected early by Spring Security StrictHttpFirewall (400),
        // and non-semicolon SQLi payloads safely return 404.
        mockMvc.perform(get("/public/chat/{slug}", sqli))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/public/chat/{slug}", "' OR '1'='1' --"))
                .andExpect(status().isNotFound());
    }

    @Test
    void otpWebhookClientBlocksSsrfMetadataCredentialsAndUntrustedHttp() {
        assertThatThrownBy(() -> otpWebhookClient.validateTargetUri(
                "https://user:pass@sms.company.local/otp", "sms.company.local"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> otpWebhookClient.validateTargetUri(
                "http://169.254.169.254/latest/meta-data/", "169.254.169.254"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> otpWebhookClient.validateTargetUri(
                "http://0.0.0.0:8080/otp", "0.0.0.0"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> otpWebhookClient.validateTargetUri(
                "file:///etc/passwd", "localhost"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> otpWebhookClient.validateTargetUri(
                "http://evil.internal/otp", "localhost,127.0.0.1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
