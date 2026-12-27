package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.OtpAuthService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.io.IOException;

/**
 * Post-password-login handler enforcing Phase 14 OTP second-step verification.
 *
 * <p>When a user's effective {@link OtpMode} requires OTP ({@code SECOND_STEP}, {@code ONLY},
 * or a group policy requiring a second step), this handler clears the SecurityContext so the
 * browser session holds zero granted authorities until the 6-digit code is verified on {@code /login/otp}.
 * If the OTP webhook is unavailable, sign-in is refused rather than silently bypassing OTP.
 */
@Slf4j
public class OtpAwareAuthenticationSuccessHandler extends SavedRequestAwareAuthenticationSuccessHandler {

    public static final String SESSION_OTP_CHALLENGE_ID = "PCB_OTP_CHALLENGE_ID";
    public static final String SESSION_OTP_MASKED_DEST = "PCB_OTP_MASKED_DEST";
    public static final String SESSION_OTP_PURPOSE = "PCB_OTP_PURPOSE";
    public static final String SESSION_OTP_ACTIVE = "PCB_OTP_ACTIVE";

    private final UserService userService;
    private final OtpAuthService otpAuthService;

    public OtpAwareAuthenticationSuccessHandler(UserService userService, OtpAuthService otpAuthService) {
        this.userService = userService;
        this.otpAuthService = otpAuthService;
        setDefaultTargetUrl("/chat");
        setAlwaysUseDefaultTargetUrl(true);
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request,
                                        HttpServletResponse response,
                                        Authentication authentication) throws IOException, ServletException {
        if (otpAuthService == null || authentication == null || authentication.getName() == null) {
            super.onAuthenticationSuccess(request, response, authentication);
            return;
        }
        User user;
        try {
            user = userService.findByUsername(authentication.getName());
        } catch (Exception ex) {
            // Whether this account needs a code is unknown, so nobody is signed in.
            log.error("Sign-in refused, because the account could not be read: user={}", authentication.getName(), ex);
            forget(request);
            response.sendRedirect(request.getContextPath() + "/login?otpError=unavailable");
            return;
        }

        OtpMode effective = user.getEffectiveOtpMode();
        if (effective == OtpMode.NONE) {
            super.onAuthenticationSuccess(request, response, authentication);
            return;
        }

        // Clear all authorities immediately so no protected endpoint opens before OTP verification.
        HttpSession session = forget(request);

        OtpAuthService.StartResult started = otpAuthService.startSecondStep(
                user, session.getId(), request.getRemoteAddr());
        if (!started.started()) {
            log.warn("Refusing sign-in because OTP second-step could not be dispatched: user={}, code={}",
                    user.getUsername(), started.errorCode());
            String code = started.errorCode() != null ? started.errorCode() : "unavailable";
            response.sendRedirect(request.getContextPath() + "/login?otpError=" + code);
            return;
        }

        session.setAttribute(SESSION_OTP_ACTIVE, Boolean.TRUE);
        session.setAttribute(SESSION_OTP_CHALLENGE_ID, started.challengeId());
        session.setAttribute(SESSION_OTP_MASKED_DEST, started.maskedDestination());
        session.setAttribute(SESSION_OTP_PURPOSE, "SECOND_STEP");
        response.sendRedirect(request.getContextPath() + "/login/otp");
    }

    /** Takes back the sign-in that the password filter has already stored in the session. */
    private static HttpSession forget(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(true);
        session.removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        return session;
    }
}
