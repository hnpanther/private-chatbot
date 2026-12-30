package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Applies account changes to users who are already signed in. The session only stores the permissions of the
 * moment of sign-in, so every request reads the account again:
 * <ul>
 *   <li>A disabled or deleted account, a new password and a new sign-in method end the session.</li>
 *   <li>Changed groups and permissions apply to this request without a new sign-in.</li>
 * </ul>
 * API keys have their own check and are not affected.
 */
@Slf4j
public class CurrentAccessFilter extends OncePerRequestFilter {

    private static final String CHECKED = CurrentAccessFilter.class.getName() + ".CHECKED";

    private final UserService userService;

    public CurrentAccessFilter(UserService userService) {
        this.userService = userService;
    }

    /** Bundled files are public, so they need no database query. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return path.startsWith("/css/") || path.startsWith("/js/") || path.startsWith("/images/")
                || path.startsWith("/fonts/") || path.startsWith("/webjars/");
    }

    /** A streamed answer is authorized a second time when it ends, from the old permissions of the session. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal signedIn)) {
            chain.doFilter(request, response);
            return;
        }
        if (request.getDispatcherType() == DispatcherType.ASYNC
                && request.getAttribute(CHECKED) instanceof Authentication checked) {
            // The end of a request that was already checked. Its response has started, so it cannot be refused now.
            use(checked);
            chain.doFilter(request, response);
            return;
        }

        UserPrincipal current = userService.currentPrincipal(signedIn.getId()).orElse(null);
        if (current == null || !current.isEnabled() || !current.getPassword().equals(signedIn.getPassword())
                || current.getLoginType() != signedIn.getLoginType()
                || current.getSecurityVersion() != signedIn.getSecurityVersion()) {
            log.info("Session ended after an account change: username={}", signedIn.getUsername());
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            SecurityContextHolder.clearContext();
            if (request.getRequestURI().startsWith(request.getContextPath() + "/api/")) {
                // Scripts would follow a redirect and read the sign-in page as an answer.
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getWriter().write("{\"success\":false,\"errorMessage\":\"دسترسی حساب شما تغییر کرده است. دوباره وارد شوید.\"}");
            } else {
                response.sendRedirect(request.getContextPath() + "/login");
            }
            return;
        }

        var refreshed = new UsernamePasswordAuthenticationToken(current, null, current.getAuthorities());
        refreshed.setDetails(authentication.getDetails());
        request.setAttribute(CHECKED, refreshed);
        use(refreshed);
        chain.doFilter(request, response);
    }

    /** A new context, because the old one belongs to the session and is shared with parallel requests. */
    private static void use(Authentication authentication) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
    }
}
