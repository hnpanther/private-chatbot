package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.*;
import com.hnp.privatechatbot.repository.*;
import com.hnp.privatechatbot.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end integration tests verifying:
 * <ol>
 *   <li>Strict department-manager document upload and assignment scoping (only owning department hierarchy chatbots).</li>
 *   <li>100% offline numeric PNG CAPTCHA across password login, mobile OTP login, and self-registration.</li>
 * </ol>
 */
@SpringBootTest
@Transactional
@TestPropertySource(properties = {
        "app.captcha.enabled=true",
        "app.registration.enabled=true"
})
class CaptchaAndDeptDocumentScopeTest {

    @Autowired private WebApplicationContext context;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private ChatBotRepository chatBotRepository;
    @Autowired private KnowledgeDocumentRepository documentRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private UserService userService;
    @Autowired private ChatbotAccessService accessService;
    @Autowired private AccessRequestService accessRequestService;
    @Autowired private AppSettingService appSettingService;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void departmentManagerCanOnlySeeAndUploadDocumentsForOwnDepartmentChatbots() throws Exception {
        Department deptA = saveDept("واحد فناوری تست", "IT-DocScope", null);
        Department deptAChild = saveDept("زیرواحد پشتیبانی تست", "Helpdesk-DocScope", deptA);
        Department deptB = saveDept("واحد مالی تست", "Finance-DocScope", null);

        ChatBot botA = saveBot("چت‌بات فناوری تست", deptA, false);
        ChatBot botAChild = saveBot("چت‌بات پشتیبانی تست", deptAChild, false);
        ChatBot botB = saveBot("چت‌بات مالی تست", deptB, false);

        // Even if Dept A is granted chat usage on Dept B's chatbot via further departments,
        // Dept A's manager MUST NOT be able to add documents to Dept B's chatbot.
        accessService.saveSettings(botB, List.of(deptA.getId()), List.of());

        Role deptAdminRole = roleRepository.findByName("ROLE_DEPT_ADMIN").orElseThrow();
        User deptAMgr = createUser("it_doc_mgr", "مدیر فناوری", "itdoc@corp.local", "09129010001",
                Set.of(deptAdminRole.getId()), Set.of(deptA.getId()));
        var asDeptMgr = SecurityMockMvcRequestPostProcessors.user(userService.createUserDetailsFromUser(deptAMgr.getUsername()));

        // /admin/documents shows ONLY Dept A & Dept A Child chatbots — NEVER Dept B's chatbot and NEVER globalScope switch
        mvc().perform(get("/admin/documents").with(asDeptMgr))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("چت‌بات فناوری تست")))
                .andExpect(content().string(containsString("چت‌بات پشتیبانی تست")))
                .andExpect(content().string(not(containsString("چت‌بات مالی تست"))))
                .andExpect(content().string(not(containsString("id=\"uploadGlobalScope\""))));

        MockMultipartFile file = new MockMultipartFile("file", "it-guide.txt", "text/plain",
                "راهنمای فنی واحد فناوری".getBytes(StandardCharsets.UTF_8));

        // Allowed: upload to Dept A's own chatbot
        mvc().perform(multipart("/admin/documents/upload-file")
                        .file(file)
                        .param("chatbotIds", String.valueOf(botA.getId()))
                        .with(asDeptMgr)
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ADDED"));

        // Forbidden: upload to Dept B's chatbot
        MockMultipartFile badBotFile = new MockMultipartFile("file", "finance-bad.txt", "text/plain",
                "محتوای غیرمجاز".getBytes(StandardCharsets.UTF_8));
        mvc().perform(multipart("/admin/documents/upload-file")
                        .file(badBotFile)
                        .param("chatbotIds", String.valueOf(botB.getId()))
                        .with(asDeptMgr)
                        .with(csrf()))
                .andExpect(status().isForbidden());

        // Forbidden: upload as globalScope = true
        MockMultipartFile globalFile = new MockMultipartFile("file", "global-bad.txt", "text/plain",
                "محتوای عمومی غیرمجاز".getBytes(StandardCharsets.UTF_8));
        mvc().perform(multipart("/admin/documents/upload-file")
                        .file(globalFile)
                        .param("globalScope", "true")
                        .param("chatbotIds", String.valueOf(botA.getId()))
                        .with(asDeptMgr)
                        .with(csrf()))
                .andExpect(status().isForbidden());

        // Forbidden: reassign existing Dept A document to Dept B's chatbot or globalScope=true
        KnowledgeDocument savedDoc = documentRepository.findAll().stream()
                .filter(d -> "it-guide.txt".equals(d.getOriginalFilename()))
                .findFirst().orElseThrow();
        mvc().perform(post("/admin/documents/" + savedDoc.getId() + "/assign")
                        .param("chatbotIds", String.valueOf(botB.getId()))
                        .with(asDeptMgr)
                        .with(csrf()))
                .andExpect(status().isForbidden());
        mvc().perform(post("/admin/documents/" + savedDoc.getId() + "/assign")
                        .param("globalScope", "true")
                        .param("chatbotIds", String.valueOf(botA.getId()))
                        .with(asDeptMgr)
                        .with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    void offlineNumericCaptchaEnforcedOnPasswordLoginMobileOtpAndRegistration() throws Exception {
        // 1. CAPTCHA image endpoint returns valid PNG bytes + 5-digit session code + no-store header
        MockHttpSession session = new MockHttpSession();
        byte[] png = mvc().perform(get("/captcha/image").session(session))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn().getResponse().getContentAsByteArray();

        assertThat(png.length).isGreaterThan(200);
        assertThat(png[0]).isEqualTo((byte) 0x89);
        assertThat(png[1]).isEqualTo((byte) 0x50); // 'P'
        assertThat(png[2]).isEqualTo((byte) 0x4E); // 'N'
        assertThat(png[3]).isEqualTo((byte) 0x47); // 'G'

        String code = (String) session.getAttribute(CaptchaService.SESSION_ATTR_CODE);
        assertThat(code).matches("\\d{5}");

        // 2. Password login rejected when CAPTCHA is wrong, and challenge is consumed
        mvc().perform(post("/login").session(session).with(csrf())
                        .param("username", "admin")
                        .param("password", "admin123")
                        .param("captcha", "00000"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?captchaError=true"));
        assertThat(session.getAttribute(CaptchaService.SESSION_ATTR_CODE)).isNull();

        // 3. Password login succeeds with Persian digits converted cleanly, and cannot be replayed
        mvc().perform(get("/captcha/image").session(session)).andExpect(status().isOk());
        String freshCode = (String) session.getAttribute(CaptchaService.SESSION_ATTR_CODE);
        String persianCode = toPersianDigits(freshCode);

        mvc().perform(post("/login").session(session).with(csrf())
                        .param("username", "admin")
                        .param("password", "admin123")
                        .param("captcha", persianCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/chat"));

        // Replay of the already-consumed code must fail
        mvc().perform(post("/login").session(session).with(csrf())
                        .param("username", "admin")
                        .param("password", "admin123")
                        .param("captcha", freshCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?captchaError=true"));

        // 4. Mobile OTP login requires valid CAPTCHA before triggering OTP request
        appSettingService.updateOtpWebhookSettings(true, true, "http://127.0.0.1:9/otp", "test-secret-0123456789", false, 10, "127.0.0.1", "admin");
        MockHttpSession mobileSession = new MockHttpSession();
        mvc().perform(get("/captcha/image").session(mobileSession)).andExpect(status().isOk());
        String mobileCode = (String) mobileSession.getAttribute(CaptchaService.SESSION_ATTR_CODE);

        mvc().perform(post("/login/otp/request").session(mobileSession).with(csrf())
                        .param("mobile", "09123334455")
                        .param("captcha", "99999"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?mode=mobile"))
                .andExpect(flash().attributeExists("errorMsg"));

        mvc().perform(get("/captcha/image").session(mobileSession)).andExpect(status().isOk());
        mobileCode = (String) mobileSession.getAttribute(CaptchaService.SESSION_ATTR_CODE);
        mvc().perform(post("/login/otp/request").session(mobileSession).with(csrf())
                        .param("mobile", "09123334455")
                        .param("captcha", mobileCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login/otp"));

        // 5. Public registration requires valid CAPTCHA before creating an access request
        Department dept = saveDept("واحد ثبت‌نام کپچا", "RegCaptcha", null);
        ChatBot openBot = saveBot("چت‌بات ثبت‌نام کپچا", dept, true);

        MockHttpSession regSession = new MockHttpSession();
        mvc().perform(get("/register").session(regSession))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/captcha/image")));
        mvc().perform(get("/captcha/image").session(regSession)).andExpect(status().isOk());

        // Wrong CAPTCHA -> rejected with flash error, zero pending requests created
        mvc().perform(post("/register").session(regSession).with(csrf())
                        .param("fullName", "کاربر ثبت‌نام کپچا")
                        .param("email", "regcap@corp.local")
                        .param("mobile", "09128887766")
                        .param("chatbotId", String.valueOf(openBot.getId()))
                        .param("note", "توضیح کامل جهت تست کپچای فرم ثبت‌نام")
                        .param("captcha", "11111"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/register"))
                .andExpect(flash().attributeExists("errorMsg"));
        assertThat(accessRequestService.requests(List.of(openBot), "PENDING", "", 0).rows()).isEmpty();

        // Valid CAPTCHA -> request stored cleanly
        mvc().perform(get("/captcha/image").session(regSession)).andExpect(status().isOk());
        String regCode = (String) regSession.getAttribute(CaptchaService.SESSION_ATTR_CODE);
        mvc().perform(post("/register").session(regSession).with(csrf())
                        .param("fullName", "کاربر ثبت‌نام کپچا")
                        .param("email", "regcap@corp.local")
                        .param("mobile", "09128887766")
                        .param("chatbotId", String.valueOf(openBot.getId()))
                        .param("note", "توضیح کامل جهت تست کپچای فرم ثبت‌نام")
                        .param("captcha", regCode))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/register"))
                .andExpect(flash().attributeExists("successMsg"));
        assertThat(accessRequestService.requests(List.of(openBot), "PENDING", "", 0).rows()).hasSize(1);
    }

    @Test
    void mobileAndEmailNormalizationStrictlyEnforceValidFormats() {
        // Valid 11-digit Iranian mobile formats all normalize to 09XXXXXXXXX
        assertThat(com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile("09112347633")).isEqualTo("09112347633");
        assertThat(com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile("۰۹۱۱۲۳۴۷۶۳۳")).isEqualTo("09112347633");
        assertThat(com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile("+98 911-234-7633")).isEqualTo("09112347633");
        assertThat(com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile("00989112347633")).isEqualTo("09112347633");
        assertThat(com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile("9112347633")).isEqualTo("09112347633");

        // Invalid lengths, wrong prefix, or non-digits MUST be rejected
        for (String bad : List.of("1234567890", "08112347633", "0911234763", "091123476331", "0911234763a", "00112347633")) {
            assertThatThrownBy(() -> com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeMobile(bad))
                    .as("Expected invalid mobile '%s' to be rejected", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Valid emails normalize to lowercase; malformed emails MUST be rejected
        assertThat(com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeEmail("  User.Name+1@Company.Local  "))
                .isEqualTo("user.name+1@company.local");
        for (String badEmail : List.of("admin@localhost", "user..name@company.local", ".user@company.local",
                "user@-company.local", "user@company.", "not-an-email")) {
            assertThatThrownBy(() -> com.hnp.privatechatbot.util.OtpCryptoUtil.normalizeEmail(badEmail))
                    .as("Expected invalid email '%s' to be rejected", badEmail)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String toPersianDigits(String ascii) {
        StringBuilder sb = new StringBuilder(ascii.length());
        for (int i = 0; i < ascii.length(); i++) {
            sb.append((char) ('\u06F0' + (ascii.charAt(i) - '0')));
        }
        return sb.toString();
    }

    private Department saveDept(String name, String nameEn, Department parent) {
        Department d = new Department();
        d.setName(name);
        d.setNameEn(nameEn);
        d.setParent(parent);
        d.setActive(true);
        return departmentRepository.saveAndFlush(d);
    }

    private ChatBot saveBot(String name, Department dept, boolean regOpen) {
        ChatBot b = new ChatBot();
        b.setName(name);
        b.setDepartment(dept);
        b.setActive(true);
        b.setRegistrationOpen(regOpen);
        return chatBotRepository.saveAndFlush(b);
    }

    private User createUser(String username, String fullName, String email, String mobile,
                            Set<Long> roleIds, Set<Long> deptIds) {
        UserCreateRequest req = new UserCreateRequest();
        req.setUsername(username);
        req.setFullName(fullName);
        req.setEmail(email);
        req.setMobile(mobile);
        req.setPassword("StrongPass123!");
        req.setRoleIds(roleIds);
        req.setDepartmentIds(deptIds);
        return userService.createUser(req);
    }
}
