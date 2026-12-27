package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.entity.OtpChallenge;
import com.hnp.privatechatbot.security.OtpAwareAuthenticationSuccessHandler;
import com.hnp.privatechatbot.service.OtpAuthService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Serves the sign-in page and coordinates Phase 14 One-Time Password (OTP) verification.
 *
 * <p>The default sign-in form uses username + password (local database and/or Active Directory).
 * Users with {@code OtpMode.ONLY} may switch to the mobile-phone tab ({@code POST /login/otp/request}),
 * while users with {@code OtpMode.SECOND_STEP} (or a group requiring a second step) are redirected
 * to {@code /login/otp} automatically after password verification.
 */
@Controller
@Slf4j
public class AuthController {

    private final OtpAuthService otpAuthService;
    private final UserService userService;
    private final HttpSessionSecurityContextRepository securityContextRepository =
            new HttpSessionSecurityContextRepository();

    private static final String SESSION_OTP_REQUESTED_AT = "OTP_REQUESTED_AT";

    @Autowired
    public AuthController(@Autowired(required = false) OtpAuthService otpAuthService,
                          @Autowired(required = false) UserService userService) {
        this.otpAuthService = otpAuthService;
        this.userService = userService;
    }

    /** Absent in tests that build this controller by hand. */
    @Autowired(required = false)
    private com.hnp.privatechatbot.service.AccessRequestService accessRequests;

    @Autowired(required = false)
    private com.hnp.privatechatbot.service.CaptchaService captchaService;

    /** Renders the login view or redirects authenticated sessions straight to the chat workspace. */
    @GetMapping("/login")
    public String loginPage(@RequestParam(required = false) String error,
                            @RequestParam(required = false) String logout,
                            @RequestParam(required = false) String locked,
                            @RequestParam(required = false) String otpError,
                            @RequestParam(required = false) String captchaError,
                            @RequestParam(required = false, defaultValue = "password") String mode,
                            Authentication authentication,
                            Model model) {
        if (authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && error == null && logout == null && locked == null && otpError == null && captchaError == null) {
            return "redirect:/chat";
        }

        if (locked != null) {
            log.debug("Login page rendered with temporary lockout notice");
            model.addAttribute("lockedMsg", "تلاش‌های ناموفق بیش از حد مجاز بوده است. لطفاً چند دقیقه دیگر دوباره تلاش کنید.");
        }
        if (captchaError != null) {
            log.debug("Login page rendered with CAPTCHA verification error");
            model.addAttribute("errorMsg", "کد امنیتی (عدد تصویر) نادرست یا منقضی شده است. لطفاً دوباره تلاش کنید.");
        }
        if (error != null) {
            log.debug("Login page rendered with authentication error");
            model.addAttribute("errorMsg", "نام کاربری یا رمز عبور اشتباه است");
        }
        if (otpError != null) {
            model.addAttribute("errorMsg", mapOtpError(otpError));
        }
        if (logout != null) {
            log.debug("Login page rendered after successful logout");
            model.addAttribute("logoutMsg", "شما با موفقیت از سیستم خارج شدید");
        }
        boolean mobileLoginEnabled = otpAuthService != null && otpAuthService.isMobileLoginEnabled();
        model.addAttribute("mobileLoginEnabled", mobileLoginEnabled);
        model.addAttribute("registrationOpen", accessRequests != null && accessRequests.isPublicFormOpen());
        model.addAttribute("captchaEnabled", captchaService != null && captchaService.isEnabled());
        model.addAttribute("loginMode", "mobile".equalsIgnoreCase(mode) && mobileLoginEnabled ? "mobile" : "password");
        return "auth/login";
    }

    /**
     * Starts a passwordless mobile-phone OTP login flow. Always redirects to {@code /login/otp}
     * with a uniform non-disclosing notice unless mobile login is disabled, CAPTCHA fails, or rate-limited.
     */
    @PostMapping("/login/otp/request")
    public String requestMobileOtp(@RequestParam String mobile,
                                   @RequestParam(value = "captcha", required = false) String captcha,
                                   HttpServletRequest request,
                                   RedirectAttributes ra) {
        if (otpAuthService == null || !otpAuthService.isMobileLoginEnabled()) {
            ra.addFlashAttribute("errorMsg", "ورود مستقیم با شماره تلفن همراه توسط مدیر سامانه غیرفعال شده است.");
            return "redirect:/login";
        }
        if (captchaService != null && captchaService.isEnabled()
                && !captchaService.verifyAndConsume(request.getSession(false), captcha)) {
            ra.addFlashAttribute("errorMsg", "کد امنیتی (عدد تصویر) نادرست یا منقضی شده است. لطفاً دوباره تلاش کنید.");
            return "redirect:/login?mode=mobile";
        }
        HttpSession session = request.getSession(true);
        SecurityContextHolder.clearContext();
        session.removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);

        OtpAuthService.StartResult result = otpAuthService.requestMobileOnlyLogin(
                mobile, session.getId(), request.getRemoteAddr());
        if (!result.started()) {
            ra.addFlashAttribute("errorMsg", result.errorMessageFa());
            return "redirect:/login?mode=mobile";
        }

        session.setAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_ACTIVE, Boolean.TRUE);
        session.setAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID, result.challengeId());
        session.setAttribute(SESSION_OTP_REQUESTED_AT, System.currentTimeMillis());
        session.removeAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_MASKED_DEST);
        session.setAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_PURPOSE, OtpChallenge.PURPOSE_MOBILE_ONLY);
        ra.addFlashAttribute("infoMsg", "در صورت مجاز بودن شماره واردشده، کد تایید ۶ رقمی ارسال شد.");
        return "redirect:/login/otp";
    }

    /** Renders the 6-digit OTP verification screen for an active session-bound challenge. */
    @GetMapping("/login/otp")
    public String otpVerifyPage(HttpServletRequest request, Authentication authentication, Model model) {
        if (authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)) {
            return "redirect:/chat";
        }
        HttpSession session = request.getSession(false);
        if (session == null || !Boolean.TRUE.equals(session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_ACTIVE))) {
            return "redirect:/login";
        }
        model.addAttribute("maskedDestination",
                session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_MASKED_DEST));
        model.addAttribute("otpPurpose",
                session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_PURPOSE));
        model.addAttribute("canResend",
                session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID) != null);
        return "auth/otp";
    }

    /** Verifies the submitted 6-digit OTP code, rotates the HTTP session ID, and completes sign-in. */
    @PostMapping("/login/otp/verify")
    public String verifyOtp(@RequestParam String code,
                            HttpServletRequest request,
                            HttpServletResponse response,
                            RedirectAttributes ra) {
        HttpSession session = request.getSession(false);
        if (otpAuthService == null || userService == null || session == null
                || !Boolean.TRUE.equals(session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_ACTIVE))) {
            return "redirect:/login";
        }

        String challengeId = (String) session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID);
        OtpAuthService.VerifyResult result = otpAuthService.verify(
                challengeId, session.getId(), code, request.getRemoteAddr(), isMobileOnly(session));
        if (!result.verified()) {
            if (result.locked()) {
                clearOtpSession(session);
                return "redirect:/login?locked=true";
            }
            ra.addFlashAttribute("errorMsg", result.errorMessageFa());
            return "redirect:/login/otp";
        }

        clearOtpSession(session);
        // Rotate the session identifier upon privilege elevation to prevent session fixation.
        request.changeSessionId();

        UserDetails principal = userService.createUserDetailsFromUser(result.user().getUsername());
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                principal, null, principal.getAuthorities());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);

        return "redirect:/chat";
    }

    /** Resends a new 6-digit OTP code after enforcing the 60-second cooldown. */
    @PostMapping("/login/otp/resend")
    public String resendOtp(HttpServletRequest request, RedirectAttributes ra) {
        HttpSession session = request.getSession(false);
        if (otpAuthService == null || session == null
                || !Boolean.TRUE.equals(session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_ACTIVE))) {
            return "redirect:/login";
        }
        String challengeId = (String) session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID);
        if (isMobileOnly(session)) {
            return resendMobileOnly(challengeId, session, request, ra);
        }
        OtpAuthService.StartResult resent = otpAuthService.resend(
                challengeId, session.getId(), request.getRemoteAddr());
        if (!resent.started()) {
            ra.addFlashAttribute("errorMsg", resent.errorMessageFa());
            return "redirect:/login/otp";
        }
        session.setAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID, resent.challengeId());
        ra.addFlashAttribute("infoMsg", "کد تایید جدید ارسال شد.");
        return "redirect:/login/otp";
    }

    /** The waiting time is kept in the session, so an unknown number has to wait as well. */
    private String resendMobileOnly(String challengeId, HttpSession session, HttpServletRequest request, RedirectAttributes ra) {
        Object requestedAt = session.getAttribute(SESSION_OTP_REQUESTED_AT);
        long waited = System.currentTimeMillis() - (requestedAt instanceof Long time ? time : 0L);
        if (waited < OtpAuthService.RESEND_COOLDOWN_SECONDS * 1000L) {
            ra.addFlashAttribute("errorMsg", "لطفاً حداقل ۶۰ ثانیه پیش از درخواست مجدد کد صبر کنید.");
            return "redirect:/login/otp";
        }
        OtpAuthService.StartResult resent = otpAuthService.resendMobileOnly(challengeId, session.getId(), request.getRemoteAddr());
        if (!resent.started()) {
            ra.addFlashAttribute("errorMsg", resent.errorMessageFa());
            return "redirect:/login/otp";
        }
        session.setAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID, resent.challengeId());
        session.setAttribute(SESSION_OTP_REQUESTED_AT, System.currentTimeMillis());
        ra.addFlashAttribute("infoMsg", "در صورت مجاز بودن شماره واردشده، کد تایید جدید ارسال شد.");
        return "redirect:/login/otp";
    }

    private static boolean isMobileOnly(HttpSession session) {
        return OtpChallenge.PURPOSE_MOBILE_ONLY.equals(session.getAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_PURPOSE));
    }

    private static void clearOtpSession(HttpSession session) {
        session.removeAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_ACTIVE);
        session.removeAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_CHALLENGE_ID);
        session.removeAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_MASKED_DEST);
        session.removeAttribute(OtpAwareAuthenticationSuccessHandler.SESSION_OTP_PURPOSE);
        session.removeAttribute(SESSION_OTP_REQUESTED_AT);
    }

    private static String mapOtpError(String code) {
        return switch (code) {
            case "no_contact" -> "برای این حساب شماره تلفن همراه یا ایمیل ثبت نشده است. با مدیر سامانه تماس بگیرید.";
            case "rate_limited" -> "تعداد درخواست‌های کد یک‌بارمصرف بیش از حد مجاز است. دقایقی دیگر تلاش کنید.";
            case "disabled" -> "حساب کاربری غیرفعال است.";
            default -> "سرویس ارسال کد یک‌بارمصرف در دسترس نیست. ورود بدون تایید دومرحله‌ای ممکن نیست.";
        };
    }
}
