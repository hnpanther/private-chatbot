package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.security.ActiveDirectoryCustomAuthenticationProvider;
import com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter;
import com.hnp.privatechatbot.security.CaptchaLoginFilter;
import com.hnp.privatechatbot.security.CurrentAccessFilter;
import com.hnp.privatechatbot.security.LockoutAuthenticationManager;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.security.OtpAwareAuthenticationSuccessHandler;
import com.hnp.privatechatbot.service.ApiKeyService;
import com.hnp.privatechatbot.service.CaptchaService;
import com.hnp.privatechatbot.service.OtpAuthService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.ExceptionMappingAuthenticationFailureHandler;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.HeaderWriter;
import org.springframework.security.web.header.writers.CompositeHeaderWriter;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter;
import java.util.List;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Spring Security configuration combining:
 * <ul>
 *   <li>Enterprise Active Directory / LDAPS + local BCrypt authentication + brute-force lockout</li>
 *   <li>Granular role &amp; custom-group {@code PERM_*} authorization across Admin modules</li>
 *   <li>Stateless {@link ApiKeyAuthenticationFilter} ({@code Bearer pck_...} / {@code X-API-Key: pck_...})
 *       with JSON 401 responses for the external pgVector ingestion API ({@code /api/v1/external/**})</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    /**
     * Enforced on every response. Scripts run only from this application's own files, so markup that slips
     * through escaping cannot execute. Inline styles stay allowed because the templates and widgets use
     * style attributes. {@code data:} images are the small SVG icons inside the Bootstrap stylesheet.
     * Only {@link #DIAGRAM_FRAME} is served with a different, stricter policy.
     */
    static final String CONTENT_SECURITY_POLICY = String.join("; ",
            "default-src 'self'",
            "script-src 'self'",
            "script-src-attr 'none'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data:",
            "font-src 'self'",
            "connect-src 'self'",
            "worker-src 'none'",
            "object-src 'none'",
            "base-uri 'none'",
            "form-action 'self'",
            "frame-ancestors 'none'");

    /** Static page that renders untrusted Mermaid text. Only this application may embed it. */
    static final String DIAGRAM_FRAME = "/js/diagram-frame.html";

    /** The sandbox gives the frame an opaque origin: no cookies, network requests, forms or navigation of the page. */
    static final String DIAGRAM_FRAME_POLICY = String.join("; ",
            "default-src 'none'",
            "script-src 'self'",
            "script-src-attr 'none'",
            "style-src 'unsafe-inline'",
            "img-src data:",
            "font-src data:",
            "base-uri 'none'",
            "form-action 'none'",
            "frame-ancestors 'self'",
            "sandbox allow-scripts");

    private final boolean activeDirectoryEnabled;
    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final ActiveDirectoryCustomAuthenticationProvider activeDirectoryCustomAuthenticationProvider;
    private final ApiKeyService apiKeyService;
    private final OtpAuthService otpAuthService;

    @Autowired(required = false)
    private CaptchaService captchaService;

    @org.springframework.beans.factory.annotation.Value("${app.external-rag.enabled:false}")
    private boolean externalRagEnabled;

    public SecurityConfig(UserService userService,
                          PasswordEncoder passwordEncoder,
                          ActiveDirectoryCustomAuthenticationProvider activeDirectoryCustomAuthenticationProvider,
                          AuthProperties authProperties,
                          @Autowired(required = false) ApiKeyService apiKeyService,
                          @Autowired(required = false) OtpAuthService otpAuthService) {
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.activeDirectoryCustomAuthenticationProvider = activeDirectoryCustomAuthenticationProvider;
        this.activeDirectoryEnabled = authProperties.ldap().activedirectory().enabled();
        this.apiKeyService = apiKeyService;
        this.otpAuthService = otpAuthService;
    }

    /** Local database authentication provider using Spring Security 7 constructor API. */
    @Bean
    public DaoAuthenticationProvider daoAuthenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userService);
        provider.setPasswordEncoder(passwordEncoder);
        return provider;
    }

    /**
     * Builds the application's {@link AuthenticationManager} combining Active Directory (when enabled),
     * local database BCrypt verification, and {@link LockoutAuthenticationManager}.
     */
    @Bean
    public AuthenticationManager authenticationManager(HttpSecurity http, LoginAttempts loginAttempts) throws Exception {
        AuthenticationManagerBuilder builder = http.getSharedObject(AuthenticationManagerBuilder.class);
        if (activeDirectoryEnabled) {
            builder.authenticationProvider(activeDirectoryCustomAuthenticationProvider)
                    .authenticationProvider(daoAuthenticationProvider());
        } else {
            builder.authenticationProvider(daoAuthenticationProvider());
        }
        return new LockoutAuthenticationManager(builder.build(), loginAttempts);
    }

    /**
     * Dedicated stateless, API-key-only filter chain for {@code /api/v1/external/**} (A09).
     * Never accepts browser session cookies so CSRF-exempt external ingestion cannot be invoked via a logged-in session.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain externalApiFilterChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/api/v1/external", "/api/v1/external/**")
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .csrf(csrf -> csrf.disable())
            .addFilterBefore(new ApiKeyAuthenticationFilter(apiKeyService, externalRagEnabled),
                    UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                .anyRequest().hasAuthority(ApiKeyAuthenticationFilter.AUTHORITY_EXTERNAL_API_KEY)
            )
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((request, response, authException) -> {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write("{\"success\":false,\"error\":\"Invalid, missing, expired, or revoked API key\"}");
                })
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write("{\"success\":false,\"error\":\"API key lacks required scope or ownership\"}");
                })
            );
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain filterChain(HttpSecurity http, AuthenticationManager authenticationManager) throws Exception {
        RequestMatcher diagramFrame = PathPatternRequestMatcher.pathPattern(DIAGRAM_FRAME);
        http
            .authenticationManager(authenticationManager)
            .addFilterBefore(new CaptchaLoginFilter(captchaService), UsernamePasswordAuthenticationFilter.class)
            // Disabled accounts and changed permissions take effect with the next request.
            .addFilterBefore(new CurrentAccessFilter(userService), CaptchaLoginFilter.class)
            .authorizeHttpRequests(auth -> auth
                // Permit all bundled static assets and WebJars for 100% offline UI rendering
                .requestMatchers("/css/**", "/js/**", "/images/**", "/fonts/**", "/webjars/**").permitAll()
                .requestMatchers("/login", "/login/otp", "/login/otp/**", "/register", "/captcha/image", "/error", "/brand/logo").permitAll()
                // Isolated public chatbots (rate-limited, token-capped, strictly SCOPED RAG only)
                .requestMatchers("/public/chat/**", "/api/public/chat/**").permitAll()

                // Granular Admin Panel permissions (compatible with built-in FixedRoles and cloned custom groups)
                .requestMatchers("/admin/users/import", "/admin/users/import-template").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_USERS", "PERM_ADMIN_IMPORT_USERS")
                .requestMatchers("/admin/users/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_USERS")
                // A group can carry every permission, so editing groups would make a user manager a full administrator.
                .requestMatchers("/admin/roles/**").hasRole("ADMIN")
                .requestMatchers("/admin/departments/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_DEPARTMENTS")
                .requestMatchers("/admin/api-keys/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_API_KEYS")
                .requestMatchers("/admin/settings/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_SETTINGS")
                // Archived deleted conversations and permanent purge are strictly reserved for full administrators.
                .requestMatchers("/admin/chats/*/purge").hasRole("ADMIN")
                .requestMatchers("/admin/chats/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_AUDIT_CHATS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_AUDIT_CHATS)
                .requestMatchers("/admin/attachments/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_ATTACHMENTS")
                .requestMatchers("/admin/feedback/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_REVIEW_FEEDBACK")
                .requestMatchers("/admin/tests/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_TESTS")
                .requestMatchers("/admin/guardrails/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_GUARDRAILS")
                .requestMatchers("/admin/prompts/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_PROMPTS")
                // Reports contain SQL text. No permission opens them, only the full administrator.
                .requestMatchers("/admin/reports/**").hasRole("ADMIN")
                .requestMatchers("/admin/chatbots/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_DEPT_MANAGE_CHATBOTS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_EDIT_SETTINGS)
                // Document types apply to the whole organization, like the catalog review.
                .requestMatchers("/admin/documents/types/**").hasRole("ADMIN")
                .requestMatchers("/admin/documents/categories/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_DEPT_MANAGE_DOCUMENTS",
                        "PERM_ADMIN_MANAGE_CATEGORIES", "PERM_ADMIN_MANAGE_ACCESS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGE_RAG)
                .requestMatchers("/admin/documents/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_DEPT_MANAGE_DOCUMENTS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGE_RAG)
                // Requests, members, group limits, and access toggling. Services re-check each chatbot.
                .requestMatchers("/admin/access/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_ADMIN_MANAGE_ACCESS", "PERM_DEPT_MANAGE_ACCESS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGER)
                // Support tickets for admins, department managers, and chatbot managers.
                .requestMatchers("/admin/tickets/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_ADMIN_MANAGE_TICKETS", "PERM_DEPT_MANAGE_TICKETS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGER)
                // User support ticketing portal.
                .requestMatchers("/tickets/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_TICKET_USE")
                .requestMatchers("/admin", "/admin/").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN",
                        "PERM_DEPT_MANAGE_CHATBOTS", "PERM_DEPT_MANAGE_DOCUMENTS",
                        "PERM_DEPT_MANAGE_ACCESS", "PERM_DEPT_MANAGE_TICKETS",
                        "PERM_ADMIN_MANAGE_USERS", "PERM_ADMIN_IMPORT_USERS", "PERM_ADMIN_MANAGE_DEPARTMENTS",
                        "PERM_ADMIN_MANAGE_API_KEYS", "PERM_ADMIN_MANAGE_SETTINGS",
                        "PERM_ADMIN_AUDIT_CHATS", "PERM_ADMIN_MANAGE_ATTACHMENTS", "PERM_ADMIN_REVIEW_FEEDBACK",
                        "PERM_ADMIN_MANAGE_ACCESS", "PERM_ADMIN_MANAGE_CATEGORIES", "PERM_ADMIN_MANAGE_TICKETS",
                        "PERM_ADMIN_MANAGE_TESTS", "PERM_ADMIN_MANAGE_GUARDRAILS", "PERM_ADMIN_MANAGE_PROMPTS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGE_RAG,
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_EDIT_SETTINGS,
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_AUDIT_CHATS,
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGER)
                .requestMatchers("/admin/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            )
            .exceptionHandling(ex -> {
                LoginUrlAuthenticationEntryPoint loginEntryPoint = new LoginUrlAuthenticationEntryPoint("/login");
                ex.authenticationEntryPoint((request, response, authException) -> {
                    String path = request.getServletPath();
                    if (path == null || path.isEmpty()) {
                        String uri = request.getRequestURI();
                        String ctx = request.getContextPath();
                        path = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx))
                                ? uri.substring(ctx.length())
                                : uri;
                    }
                    if (path != null && (path.equals("/api/v1/external") || path.startsWith("/api/v1/external/"))) {
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                        response.getWriter().write("{\"success\":false,\"error\":\"Invalid, missing, expired, or revoked API key\"}");
                    } else {
                        loginEntryPoint.commence(request, response, authException);
                    }
                });
            })
            .formLogin(form -> form
                .loginPage("/login")
                .loginProcessingUrl("/login")
                .successHandler(new OtpAwareAuthenticationSuccessHandler(userService, otpAuthService))
                .failureHandler(loginFailureHandler())
                .usernameParameter("username")
                .passwordParameter("password")
                .permitAll()
            )
            .logout(logout -> logout
                .logoutUrl("/logout")
                .logoutSuccessUrl("/login?logout=true")
                .invalidateHttpSession(true)
                .clearAuthentication(true)
                .deleteCookies("JSESSIONID")
                .permitAll()
            )
            .requestCache(cache -> cache.requestCache(pageOnlyRequestCache()))
            .headers(headers -> headers
                .referrerPolicy(referrer -> referrer.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN))
                .addHeaderWriter(new StaticHeadersWriter(
                        "Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()"))
                // Replaced by the path-aware writers below, which also cover the diagram frame.
                .frameOptions(frame -> frame.disable())
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(diagramFrame,
                        framePolicy(DIAGRAM_FRAME_POLICY, XFrameOptionsHeaderWriter.XFrameOptionsMode.SAMEORIGIN)))
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(new NegatedRequestMatcher(diagramFrame),
                        framePolicy(CONTENT_SECURITY_POLICY, XFrameOptionsHeaderWriter.XFrameOptionsMode.DENY)))
            )
            .csrf(csrf -> csrf
                // Enforce CSRF on all cookie-authenticated browser APIs (/api/chat/**);
                // exempt only stateless API-key ingestion and unauthenticated public chat endpoints.
                .ignoringRequestMatchers("/api/v1/external/**", "/api/public/chat/**")
            );

        return http.build();
    }

    /** Content policy together with the matching header for browsers that predate frame-ancestors. */
    private static HeaderWriter framePolicy(String policy, XFrameOptionsHeaderWriter.XFrameOptionsMode mode) {
        return new CompositeHeaderWriter(List.of(
                new ContentSecurityPolicyHeaderWriter(policy), new XFrameOptionsHeaderWriter(mode)));
    }

    private static AuthenticationFailureHandler loginFailureHandler() {
        ExceptionMappingAuthenticationFailureHandler handler = new ExceptionMappingAuthenticationFailureHandler();
        handler.setExceptionMappings(Map.of(LockedException.class.getName(), "/login?locked=true"));
        handler.setDefaultFailureUrl("/login?error=true");
        return handler;
    }

    private static RequestCache pageOnlyRequestCache() {
        RequestMatcher pageNavigation = new AndRequestMatcher(
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/**"),
                new NegatedRequestMatcher(new OrRequestMatcher(
                        PathPatternRequestMatcher.pathPattern("/api/**"),
                        PathPatternRequestMatcher.pathPattern("/webjars/**"),
                        PathPatternRequestMatcher.pathPattern("/css/**"),
                        PathPatternRequestMatcher.pathPattern("/js/**"),
                        PathPatternRequestMatcher.pathPattern("/images/**"),
                        PathPatternRequestMatcher.pathPattern("/brand/**"),
                        PathPatternRequestMatcher.pathPattern("/fonts/**"),
                        PathPatternRequestMatcher.pathPattern("/favicon.ico"),
                        PathPatternRequestMatcher.pathPattern("/login"),
                        PathPatternRequestMatcher.pathPattern("/login/otp/**"),
                        PathPatternRequestMatcher.pathPattern("/captcha/**"),
                        PathPatternRequestMatcher.pathPattern("/public/chat/**"),
                        PathPatternRequestMatcher.pathPattern("/logout"),
                        PathPatternRequestMatcher.pathPattern("/error"))),
                request -> !isScriptCall(request));

        HttpSessionRequestCache requestCache = new HttpSessionRequestCache();
        requestCache.setRequestMatcher(pageNavigation);
        return requestCache;
    }

    private static boolean isScriptCall(HttpServletRequest request) {
        if ("XMLHttpRequest".equals(request.getHeader("X-Requested-With"))) {
            return true;
        }
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains("application/json") && !accept.contains("text/html");
    }
}
