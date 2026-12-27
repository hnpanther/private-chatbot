package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.security.UserPrincipal;
import com.hnp.privatechatbot.service.AccessRequestService;
import com.hnp.privatechatbot.service.AppSettingService;
import com.hnp.privatechatbot.service.ChatbotAccessService;
import com.hnp.privatechatbot.service.ChatbotDelegationService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

import java.util.Set;

/**
 * Populates the administrator-chosen brand metadata, account menu state, and pending access-request
 * notification count (for administrators, department managers, and chatbot managers) on every HTML view.
 */
@ControllerAdvice
@RequiredArgsConstructor
@Slf4j
public class BrandModelAdvice {

    private static final Set<String> ACCESS_REVIEW_AUTHORITIES = Set.of(
            "ROLE_ADMIN",
            "ROLE_DEPT_ADMIN",
            "PERM_ADMIN_MANAGE_ACCESS",
            "PERM_DEPT_MANAGE_ACCESS",
            ChatbotDelegationService.AUTHORITY_BOT_MANAGER
    );

    private final AppSettingService settings;

    @Autowired(required = false)
    private AccessRequestService accessRequests;

    @Autowired(required = false)
    private ChatbotAccessService chatbotAccess;

    @Autowired(required = false)
    private UserService userService;

    @ModelAttribute
    public void brand(Model model, HttpServletRequest request, Authentication authentication) {
        // The settings are in the database, which may be the reason for the error. The page has its own defaults.
        if (request.getDispatcherType() == DispatcherType.ERROR) return;
        // Answers for scripts have no page, so they need no settings.
        if (request.getRequestURI().startsWith(request.getContextPath() + "/api/")) return;
        AppSettingService.Brand brand = settings.brand();
        model.addAttribute("brandTitle", brand.title());
        model.addAttribute("brandSubtitle", brand.subtitle());
        model.addAttribute("brandCompanyName", brand.companyName());
        model.addAttribute("brandLogo", brand.logo());
        model.addAttribute("pendingAccessRequestCount", countPendingRequests(authentication));
    }

    private long countPendingRequests(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || accessRequests == null || chatbotAccess == null || userService == null) {
            return 0L;
        }
        boolean reviewer = authentication.getAuthorities().stream()
                .anyMatch(a -> ACCESS_REVIEW_AUTHORITIES.contains(a.getAuthority()));
        if (!reviewer) {
            return 0L;
        }
        try {
            User actor = userService.findByUsername(authentication.getName());
            if (actor == null) return 0L;
            var bots = chatbotAccess.reviewableChatBots(actor);
            return bots.isEmpty() ? 0L : accessRequests.pending(bots);
        } catch (RuntimeException ex) {
            log.debug("Skipping pending request badge lookup: {}", ex.getMessage());
            return 0L;
        }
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
