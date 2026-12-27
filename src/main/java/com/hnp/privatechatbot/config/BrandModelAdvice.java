package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.security.UserPrincipal;
import com.hnp.privatechatbot.service.AppSettingService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/**
 * Puts the administrator-chosen product name, the logo flag and the state of the account menu on every page.
 */
@ControllerAdvice
@RequiredArgsConstructor
public class BrandModelAdvice {

    private final AppSettingService settings;

    @ModelAttribute
    public void brand(Model model, HttpServletRequest request) {
        // The settings are in the database, which may be the reason for the error. The page has its own defaults.
        if (request.getDispatcherType() == DispatcherType.ERROR) return;
        // Answers for scripts have no page, so they need no settings.
        if (request.getRequestURI().startsWith(request.getContextPath() + "/api/")) return;
        AppSettingService.Brand brand = settings.brand();
        model.addAttribute("brandTitle", brand.title());
        model.addAttribute("brandSubtitle", brand.subtitle());
        model.addAttribute("brandLogo", brand.logo());
    }

    /** Shows the menu entry for requests. The page checks the same setting again. */
    @ModelAttribute("accessRequestsEnabled")
    public boolean accessRequestsEnabled() {
        return registrationEnabled;
    }

    @org.springframework.beans.factory.annotation.Value("${app.registration.enabled:false}")
    private boolean registrationEnabled;

    /** An account that signs in only through Active Directory has no local password to change. */
    @ModelAttribute("canChangePassword")
    public boolean canChangePassword(Authentication authentication) {
        return authentication != null && !(authentication.getPrincipal() instanceof UserPrincipal principal
                && principal.getLoginType() == User.LOGIN_TYPE_AD_ONLY);
    }
}
