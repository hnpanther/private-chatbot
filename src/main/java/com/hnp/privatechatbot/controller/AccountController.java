package com.hnp.privatechatbot.controller;

import com.hnp.privatechatbot.config.AuthProperties;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.security.UserPrincipal;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/** Lets every signed-in user change the own local password. Active Directory passwords are changed in the domain. */
@Controller
@RequestMapping("/account/password")
@RequiredArgsConstructor
public class AccountController {

    private static final String PAGE = "redirect:/account/password";

    private final UserService userService;
    private final LoginAttempts attempts;
    private final AuthProperties auth;

    @GetMapping
    public String form(@AuthenticationPrincipal UserDetails principal, Model model) {
        User user = userService.findByUsername(principal.getUsername());
        model.addAttribute("directoryOnly", user.getLoginType() == User.LOGIN_TYPE_AD_ONLY);
        // Only these accounts have two passwords, so only they need to know which one changes here.
        model.addAttribute("bothPasswords", user.getLoginType() == User.LOGIN_TYPE_ANY
                && auth.ldap().activedirectory().enabled());
        model.addAttribute("minLength", UserService.MIN_PASSWORD_LENGTH);
        return "account/password";
    }

    /**
     * Wrong current passwords count towards the same lockout as sign-in, so an open session cannot be used to
     * guess the password. After a change every other session of the account ends, and this one continues.
     */
    @PostMapping
    public String change(@RequestParam String currentPassword,
                         @RequestParam String newPassword,
                         @RequestParam String confirmPassword,
                         Authentication authentication,
                         HttpServletRequest request,
                         HttpServletResponse response,
                         RedirectAttributes flash) {
        String username = authentication.getName();
        if (attempts.isLocked(username)) {
            attempts.refused(username, request.getRemoteAddr());
            return refuse(flash, "تلاش‌های ناموفق بیش از حد مجاز بوده است. چند دقیقه دیگر دوباره امتحان کنید.");
        }
        if (!newPassword.equals(confirmPassword)) {
            return refuse(flash, "رمز جدید و تکرار آن یکسان نیستند.");
        }
        UserPrincipal updated;
        try {
            updated = userService.changeOwnPassword(username, currentPassword, newPassword);
        } catch (BadCredentialsException ex) {
            attempts.failed(username, request.getRemoteAddr());
            return refuse(flash, "رمز فعلی درست نیست.");
        } catch (IllegalArgumentException ex) {
            return refuse(flash, ex.getMessage());
        }
        attempts.succeeded(username);
        keepSignedIn(updated, authentication, request, response);
        flash.addFlashAttribute("successMsg", "رمز عبور تغییر کرد. نشست‌های دیگر این حساب بسته می‌شوند.");
        return PAGE;
    }

    private static String refuse(RedirectAttributes flash, String message) {
        flash.addFlashAttribute("errorMsg", message);
        return PAGE;
    }

    /** {@code CurrentAccessFilter} compares the password hash in the session, so this session needs the new one. */
    private static void keepSignedIn(UserPrincipal updated, Authentication old, HttpServletRequest request,
                                     HttpServletResponse response) {
        var renewed = new UsernamePasswordAuthenticationToken(updated, null, updated.getAuthorities());
        renewed.setDetails(old.getDetails());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(renewed);
        SecurityContextHolder.setContext(context);
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        new HttpSessionSecurityContextRepository().saveContext(context, request, response);
    }
}
