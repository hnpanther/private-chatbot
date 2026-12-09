package com.hnp.privatechatbot.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Serves the login page.
 *
 * <p>Actual credential verification (Active Directory bind and/or local BCrypt check) and
 * brute-force lockout enforcement are handled by Spring Security's authentication filter chain.
 * This controller redirects already-authenticated users to {@code /chat} and populates localized
 * Persian feedback messages for {@code ?error}, {@code ?locked}, and {@code ?logout}.
 */
@Controller
@Slf4j
public class AuthController {

    /**
     * Renders the login view or redirects authenticated sessions straight to the chat workspace.
     */
    @GetMapping("/login")
    public String loginPage(@RequestParam(required = false) String error,
                            @RequestParam(required = false) String logout,
                            @RequestParam(required = false) String locked,
                            Authentication authentication,
                            Model model) {
        if (authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && error == null && logout == null && locked == null) {
            return "redirect:/chat";
        }

        if (locked != null) {
            log.debug("Login page rendered with temporary lockout notice");
            model.addAttribute("lockedMsg", "تلاش‌های ناموفق بیش از حد مجاز بوده است. لطفاً چند دقیقه دیگر دوباره تلاش کنید.");
        }
        if (error != null) {
            log.debug("Login page rendered with authentication error");
            model.addAttribute("errorMsg", "نام کاربری یا رمز عبور اشتباه است");
        }
        if (logout != null) {
            log.debug("Login page rendered after successful logout");
            model.addAttribute("logoutMsg", "شما با موفقیت از سیستم خارج شدید");
        }
        return "auth/login";
    }
}
