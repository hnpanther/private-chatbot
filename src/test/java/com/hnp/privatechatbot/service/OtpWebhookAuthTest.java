package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end operational test suite for Phase 14 OTP Webhook Sign-In.
 *
 * <p>Starts a real loopback {@link HttpServer} simulating an organization-owned SMS/n8n webhook,
 * verifies HMAC-SHA256 request signatures, and exercises both {@code SECOND_STEP} and {@code ONLY}
 * sign-in flows, session isolation, session ID rotation, AD-only guards, and webhook outage refusal.
 */
@SpringBootTest
class OtpWebhookAuthTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WEBHOOK_SECRET = "test-webhook-signing-secret-2026";

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    @Autowired
    private AppSettingService appSettingService;

    @Autowired
    private UserService userService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private OtpWebhookClient webhookClient;

    private HttpServer webhookServer;
    private String webhookUrl;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastTimestamp = new AtomicReference<>();
    private final AtomicReference<String> lastSignature = new AtomicReference<>();
    private final AtomicInteger webhookStatus = new AtomicInteger(200);

    @BeforeEach
    void startWebhookServer() throws Exception {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        lastBody.set(null);
        lastTimestamp.set(null);
        lastSignature.set(null);
        webhookStatus.set(200);

        webhookServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webhookServer.createContext("/otp", exchange -> {
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            lastBody.set(new String(bodyBytes, StandardCharsets.UTF_8));
            lastTimestamp.set(exchange.getRequestHeaders().getFirst(OtpWebhookClient.HEADER_TIMESTAMP));
            lastSignature.set(exchange.getRequestHeaders().getFirst(OtpWebhookClient.HEADER_SIGNATURE));
            int code = webhookStatus.get();
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        });
        webhookServer.start();
        webhookUrl = "http://127.0.0.1:" + webhookServer.getAddress().getPort() + "/otp";

        appSettingService.updateOtpWebhookSettings(
                true, true, webhookUrl, WEBHOOK_SECRET, false, 5, "127.0.0.1,localhost", "test");
    }

    @AfterEach
    void stopWebhookServer() {
        if (webhookServer != null) {
            webhookServer.stop(0);
        }
        appSettingService.updateOtpWebhookSettings(false, false, "", "", true, 10, "localhost,127.0.0.1", "test");
    }

    @Test
    void cryptoAndNormalizationHelpersWorkForPersianDigitsAndAesGcm() {
        assertThat(OtpCryptoUtil.normalizeMobile("+98 912-345-6789")).isEqualTo("09123456789");
        assertThat(OtpCryptoUtil.normalizeMobile("۰۹۱۲۳۴۵۶۷۸۹")).isEqualTo("09123456789");
        assertThat(OtpCryptoUtil.normalizeOtpCode("۱۲۳ ۴۵۶")).isEqualTo("123456");
        assertThat(OtpCryptoUtil.maskMobile("09123456789")).isEqualTo("0912***6789");

        byte[] key = OtpCryptoUtil.deriveKey32("master-seed");
        String enc = OtpCryptoUtil.encryptSecret(key, "super-secret-value");
        assertThat(enc).startsWith("enc:v1:").doesNotContain("super-secret-value");
        assertThat(OtpCryptoUtil.decryptSecret(key, enc)).isEqualTo("super-secret-value");

        assertThatThrownBy(() -> webhookClient.validateTargetUri("http://untrusted.example.com/otp", "localhost"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void secondStepOtpEnforcesZeroAuthoritiesBeforeCodeAndRotatesSessionOnSuccess() throws Exception {
        ensureUser("otp_second_user", "Pass1234!", "09121112233", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.SECOND_STEP);

        // Step 1: Username + password succeeds, but redirects to /login/otp instead of /chat
        MvcResult loginRes = mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", "otp_second_user")
                        .param("password", "Pass1234!"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"))
                .andReturn();

        MockHttpSession session = (MockHttpSession) loginRes.getRequest().getSession(false);
        assertThat(session).isNotNull();
        String initialSessionId = session.getId();

        // Step 2: Protected /chat MUST NOT open between password and OTP
        mockMvc.perform(get("/chat").session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));

        // Step 3: Verify real webhook received signed JSON with 6-digit code
        assertThat(lastBody.get()).isNotNull();
        String expectedSig = "sha256=" + OtpCryptoUtil.hmacSha256Hex(
                WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8),
                lastTimestamp.get() + "." + lastBody.get());
        assertThat(lastSignature.get()).isEqualTo(expectedSig);

        JsonNode payload = JSON.readTree(lastBody.get());
        assertThat(payload.path("purpose").asText()).isEqualTo("SECOND_STEP");
        assertThat(payload.path("mobile").asText()).isEqualTo("09121112233");
        String code = payload.path("code").asText();
        assertThat(code).matches("\\d{6}");

        // Step 4: Wrong code is rejected and stays on /login/otp
        String wrongCode = "000000".equals(code) ? "111111" : "000000";
        mockMvc.perform(post("/login/otp/verify")
                        .session(session)
                        .with(csrf())
                        .param("code", wrongCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"));

        // Step 5: Correct code (submitted with Persian digits!) completes sign-in and rotates session ID
        String persianCode = toPersianDigits(code);
        MvcResult verifyRes = mockMvc.perform(post("/login/otp/verify")
                        .session(session)
                        .with(csrf())
                        .param("code", persianCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/chat"))
                .andReturn();

        MockHttpSession authedSession = (MockHttpSession) verifyRes.getRequest().getSession(false);
        assertThat(authedSession.getId()).isNotEqualTo(initialSessionId);

        // Step 6: Protected /chat now opens cleanly
        mockMvc.perform(get("/chat").session(authedSession))
                .andExpect(status().isOk());
    }

    @Test
    void mobileOnlyOtpSignsInWithoutPasswordAndHidesUnknownMobiles() throws Exception {
        ensureUser("otp_mobile_user", null, "09124445566", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.ONLY);

        // Unknown mobile still redirects to /login/otp without disclosing account existence
        mockMvc.perform(post("/login/otp/request")
                        .with(csrf())
                        .param("mobile", "09998887766"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"));
        assertThat(lastBody.get()).isNull();

        // Registered mobile-only user receives webhook code and signs in without password
        MvcResult reqRes = mockMvc.perform(post("/login/otp/request")
                        .with(csrf())
                        .param("mobile", "۰۹۱۲۴۴۴۵۵۶۶"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"))
                .andReturn();

        MockHttpSession session = (MockHttpSession) reqRes.getRequest().getSession(false);
        JsonNode payload = JSON.readTree(awaitBody());
        assertThat(payload.path("purpose").asText()).isEqualTo("MOBILE_ONLY");
        String code = payload.path("code").asText();

        MvcResult verifyRes = mockMvc.perform(post("/login/otp/verify")
                        .session(session)
                        .with(csrf())
                        .param("code", code))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/chat"))
                .andReturn();

        mockMvc.perform(get("/chat").session((MockHttpSession) verifyRes.getRequest().getSession(false)))
                .andExpect(status().isOk());
    }

    @Test
    void webhookOutageRefusesSignInAndNeverSkipsOtp() throws Exception {
        ensureUser("otp_outage_user", "Pass1234!", "09127778899", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.SECOND_STEP);
        webhookStatus.set(503);

        MvcResult res = mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", "otp_outage_user")
                        .param("password", "Pass1234!"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?otpError=unavailable"))
                .andReturn();

        MockHttpSession session = (MockHttpSession) res.getRequest().getSession(false);
        mockMvc.perform(get("/chat").session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
    }

    @Test
    void disabledMobileLoginHidesLoginTabAndBlocksDirectPostAndInFlightVerify() throws Exception {
        ensureUser("otp_mobile_blocked", null, "09126667788", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.ONLY);

        // Start a mobile-only challenge while enabled, then admin turns mobile login OFF before verification
        MvcResult started = mockMvc.perform(post("/login/otp/request")
                        .with(csrf())
                        .param("mobile", "09126667788"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"))
                .andReturn();
        MockHttpSession inFlightSession = (MockHttpSession) started.getRequest().getSession(false);
        String inFlightCode = JSON.readTree(awaitBody()).path("code").asText();
        lastBody.set(null);

        // Admin disables mobile-phone login while keeping OTP webhook enabled for SECOND_STEP
        appSettingService.updateOtpWebhookSettings(
                true, false, webhookUrl, WEBHOOK_SECRET, false, 5, "127.0.0.1,localhost", "test");

        // 1. Login page must NOT render mobileLoginForm or /login/otp/request (even with ?mode=mobile)
        String loginHtml = mockMvc.perform(get("/login").param("mode", "mobile"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(loginHtml).doesNotContain("mobileLoginForm").doesNotContain("/login/otp/request");

        // 2. Direct POST /login/otp/request cannot bypass the setting
        mockMvc.perform(post("/login/otp/request")
                        .with(csrf())
                        .param("mobile", "09126667788"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        assertThat(lastBody.get()).isNull();

        // 3. Even an in-flight MOBILE_ONLY code is rejected upon verify once disabled
        mockMvc.perform(post("/login/otp/verify")
                        .session(inFlightSession)
                        .with(csrf())
                        .param("code", inFlightCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"));
        mockMvc.perform(get("/chat").session(inFlightSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
    }

    @Test
    void adOnlyUserCannotUseMobileOnlyOtpMode() {
        UserCreateRequest req = new UserCreateRequest();
        req.setUsername("ad_only_otp_reject");
        req.setFullName("AD Only User");
        req.setLoginType(User.LOGIN_TYPE_AD_ONLY);
        req.setOtpMode(OtpMode.ONLY);
        req.setMobile("09120001122");

        assertThatThrownBy(() -> userService.createUser(req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Active Directory");
    }

    @Test
    void otpCannotBeEnabledWithoutMobileAndDuplicateMobilesAreRejected() {
        // SECOND_STEP without mobile must fail
        UserCreateRequest noMobileSecond = new UserCreateRequest();
        noMobileSecond.setUsername("otp_no_mobile_second");
        noMobileSecond.setPassword("Pass1234!");
        noMobileSecond.setFullName("No Mobile");
        noMobileSecond.setLoginType(User.LOGIN_TYPE_LOCAL_ONLY);
        noMobileSecond.setOtpMode(OtpMode.SECOND_STEP);
        assertThat(noMobileSecond.isMobilePresentWhenOtpEnabled()).isFalse();
        assertThatThrownBy(() -> userService.createUser(noMobileSecond))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("شماره تلفن همراه");

        // ONLY without mobile must fail
        UserCreateRequest noMobileOnly = new UserCreateRequest();
        noMobileOnly.setUsername("otp_no_mobile_only");
        noMobileOnly.setFullName("No Mobile Only");
        noMobileOnly.setLoginType(User.LOGIN_TYPE_LOCAL_ONLY);
        noMobileOnly.setOtpMode(OtpMode.ONLY);
        assertThat(noMobileOnly.isMobilePresentWhenOtpEnabled()).isFalse();
        assertThatThrownBy(() -> userService.createUser(noMobileOnly))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("شماره تلفن همراه");

        // Duplicate mobile (even formatted differently with +98 / Persian digits) must fail
        ensureUser("otp_unique_owner", "Pass1234!", "09123334455", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.SECOND_STEP);
        UserCreateRequest duplicate = new UserCreateRequest();
        duplicate.setUsername("otp_duplicate_mobile");
        duplicate.setPassword("Pass1234!");
        duplicate.setFullName("Duplicate Mobile");
        duplicate.setLoginType(User.LOGIN_TYPE_LOCAL_ONLY);
        duplicate.setOtpMode(OtpMode.NONE);
        duplicate.setMobile("+98 912-333-4455");
        assertThatThrownBy(() -> userService.createUser(duplicate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("قبلاً");
    }

    private void ensureUser(String username, String password, String mobile, int loginType, OtpMode otpMode) {
        if (userRepository.existsByUsernameIgnoreCase(username)) {
            return;
        }
        Role userRole = roleRepository.findByName("ROLE_USER").orElseThrow();
        UserCreateRequest req = new UserCreateRequest();
        req.setUsername(username);
        req.setPassword(password);
        req.setFullName(username);
        req.setMobile(mobile);
        req.setLoginType(loginType);
        req.setOtpMode(otpMode);
        req.setRoleIds(Set.of(userRole.getId()));
        userService.createUser(req);
    }

    private static String toPersianDigits(String ascii) {
        StringBuilder sb = new StringBuilder(ascii.length());
        for (int i = 0; i < ascii.length(); i++) {
            char c = ascii.charAt(i);
            sb.append(c >= '0' && c <= '9' ? (char) ('\u06F0' + (c - '0')) : c);
        }
        return sb.toString();
    }

    /** Mobile-only codes are sent in the background. */
    private String awaitBody() throws InterruptedException {
        for (int i = 0; i < 100 && lastBody.get() == null; i++) Thread.sleep(50);
        assertThat(lastBody.get()).isNotNull();
        return lastBody.get();
    }

    /** What a visitor can see of a request: target, messages and the code page. */
    private java.util.List<Object> visible(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
                                           MockHttpSession session) throws Exception {
        MvcResult result = mockMvc.perform(request.session(session).with(csrf())).andReturn();
        String page = mockMvc.perform(get("/login/otp").session(session).flashAttrs(result.getFlashMap()))
                .andReturn().getResponse().getContentAsString().replaceAll("(?s)<input[^>]*_csrf[^>]*>|<meta[^>]*csrf[^>]*>", "");
        return java.util.List.of(result.getResponse().getStatus(), result.getResponse().getRedirectedUrl(),
                new java.util.TreeMap<>(result.getFlashMap()), page);
    }

    @Test
    void knownAndUnknownNumbersLookTheSameInEveryStep() throws Exception {
        ensureUser("otp_probe", null, "09125550001", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.ONLY);
        // The delivery to the known number also fails, which must stay invisible.
        webhookStatus.set(503);
        var known = new MockHttpSession();
        var unknown = new MockHttpSession();
        assertThat(visible(post("/login/otp/request").param("mobile", "09125550001"), known))
                .isEqualTo(visible(post("/login/otp/request").param("mobile", "09125550002"), unknown));
        String code = JSON.readTree(awaitBody()).path("code").asText();
        String wrong = "000000".equals(code) ? "111111" : "000000";
        assertThat(visible(post("/login/otp/resend"), known)).isEqualTo(visible(post("/login/otp/resend"), unknown));
        // More attempts than the lock allows.
        for (int i = 0; i < 7; i++) {
            assertThat(visible(post("/login/otp/verify").param("code", wrong), known))
                    .isEqualTo(visible(post("/login/otp/verify").param("code", wrong), unknown));
        }
        for (var session : java.util.List.of(known, unknown)) {
            session.setAttribute("OTP_REQUESTED_AT", System.currentTimeMillis() - 61_000);
        }
        assertThat(visible(post("/login/otp/resend"), known)).isEqualTo(visible(post("/login/otp/resend"), unknown));
        // A code whose delivery failed never signs in.
        assertThat(visible(post("/login/otp/verify").param("code", code), known).get(1)).isEqualTo("/login/otp");
    }

    @Test
    void wrongCodesLockTheMobileAccountWithoutSayingSo() throws Exception {
        ensureUser("otp_locked", null, "09125550003", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.ONLY);
        var session = new MockHttpSession();
        visible(post("/login/otp/request").param("mobile", "09125550003"), session);
        String code = JSON.readTree(awaitBody()).path("code").asText();
        String wrong = "000000".equals(code) ? "111111" : "000000";
        for (int i = 0; i < 5; i++) visible(post("/login/otp/verify").param("code", wrong), session);
        assertThat(visible(post("/login/otp/verify").param("code", code), session).get(1)).isEqualTo("/login/otp");
        mockMvc.perform(get("/chat").session(session)).andExpect(redirectedUrl("/login"));
    }

    @Autowired
    private javax.sql.DataSource dataSource;

    /** A slow webhook must not hold a connection while it answers. */
    @Test
    void noDatabaseConnectionIsHeldWhileTheWebhookAnswers() throws Exception {
        ensureUser("otp_slow_hook", "Pass1234!", "09125550004", User.LOGIN_TYPE_LOCAL_ONLY, OtpMode.SECOND_STEP);
        var pool = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean();
        AtomicInteger busy = new AtomicInteger(-1);
        webhookServer.removeContext("/otp");
        webhookServer.createContext("/otp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            // Another cached test context may run a short job, so the lowest value counts.
            int lowest = Integer.MAX_VALUE;
            for (int i = 0; i < 10; i++) {
                lowest = Math.min(lowest, pool.getActiveConnections());
                try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            busy.set(lowest);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        mockMvc.perform(post("/login").with(csrf()).param("username", "otp_slow_hook").param("password", "Pass1234!"))
                .andExpect(redirectedUrl("/login/otp"));
        assertThat(busy.get()).isZero();
    }
}
