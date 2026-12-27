package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.service.CaptchaService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Enforces the offline numeric CAPTCHA on username/password {@code POST /login} submissions
 * before {@link org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter}
 * runs, so failed CAPTCHA attempts never query Active Directory or trigger account lockout.
 */
@Slf4j
public class CaptchaLoginFilter extends OncePerRequestFilter {

    private final CaptchaService captchaService;

    public CaptchaLoginFilter(CaptchaService captchaService) {
        this.captchaService = captchaService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (captchaService != null && captchaService.isEnabled() && isLoginPost(request)) {
            String submitted = request.getParameter("captcha");
            if (!captchaService.verifyAndConsume(request.getSession(false), submitted)) {
                log.debug("Rejected POST /login due to invalid or missing CAPTCHA from ip={}", request.getRemoteAddr());
                String contextPath = request.getContextPath() != null ? request.getContextPath() : "";
                response.sendRedirect(contextPath + "/login?captchaError=true");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private static boolean isLoginPost(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            String uri = request.getRequestURI();
            String ctx = request.getContextPath();
            path = (ctx != null && !ctx.isEmpty() && uri != null && uri.startsWith(ctx))
                    ? uri.substring(ctx.length())
                    : uri;
        }
        return "/login".equals(path);
    }
}
