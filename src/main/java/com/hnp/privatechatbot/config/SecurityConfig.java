package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.security.ActiveDirectoryCustomAuthenticationProvider;
import com.hnp.privatechatbot.security.ApiKeyAuthenticationFilter;
import com.hnp.privatechatbot.security.LockoutAuthenticationManager;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.service.ApiKeyService;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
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

    private final boolean activeDirectoryEnabled;
    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final ActiveDirectoryCustomAuthenticationProvider activeDirectoryCustomAuthenticationProvider;
    private final ApiKeyService apiKeyService;

    public SecurityConfig(UserService userService,
                          PasswordEncoder passwordEncoder,
                          ActiveDirectoryCustomAuthenticationProvider activeDirectoryCustomAuthenticationProvider,
                          AuthProperties authProperties,
                          @Autowired(required = false) ApiKeyService apiKeyService) {
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.activeDirectoryCustomAuthenticationProvider = activeDirectoryCustomAuthenticationProvider;
        this.activeDirectoryEnabled = authProperties.ldap().activedirectory().enabled();
        this.apiKeyService = apiKeyService;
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

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, AuthenticationManager authenticationManager) throws Exception {
        http
            .authenticationManager(authenticationManager)
            .addFilterBefore(new ApiKeyAuthenticationFilter(apiKeyService), UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                // Permit all bundled static assets and WebJars for 100% offline UI rendering
                .requestMatchers("/css/**", "/js/**", "/images/**", "/fonts/**", "/webjars/**").permitAll()
                .requestMatchers("/login", "/error", "/brand/logo").permitAll()

                // External machine-to-machine pgVector & document ingestion REST API
                .requestMatchers("/api/v1/external/**").hasAnyAuthority(
                        ApiKeyAuthenticationFilter.AUTHORITY_EXTERNAL_API_KEY,
                        "ROLE_ADMIN",
                        "PERM_ADMIN_MANAGE_API_KEYS")

                // Granular Admin Panel permissions (compatible with built-in FixedRoles and cloned custom groups)
                .requestMatchers("/admin/users/**", "/admin/roles/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_USERS")
                .requestMatchers("/admin/departments/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_DEPARTMENTS")
                .requestMatchers("/admin/api-keys/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_API_KEYS")
                .requestMatchers("/admin/settings/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_SETTINGS")
                .requestMatchers("/admin/chats/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_AUDIT_CHATS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_AUDIT_CHATS)
                .requestMatchers("/admin/attachments/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_MANAGE_ATTACHMENTS")
                .requestMatchers("/admin/feedback/**").hasAnyAuthority(
                        "ROLE_ADMIN", "PERM_ADMIN_REVIEW_FEEDBACK")
                .requestMatchers("/admin/chatbots/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_DEPT_MANAGE_CHATBOTS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_EDIT_SETTINGS)
                .requestMatchers("/admin/documents/**").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN", "PERM_DEPT_MANAGE_DOCUMENTS",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGE_RAG)
                .requestMatchers("/admin", "/admin/").hasAnyAuthority(
                        "ROLE_ADMIN", "ROLE_DEPT_ADMIN",
                        "PERM_DEPT_MANAGE_CHATBOTS", "PERM_DEPT_MANAGE_DOCUMENTS",
                        "PERM_ADMIN_MANAGE_USERS", "PERM_ADMIN_MANAGE_DEPARTMENTS",
                        "PERM_ADMIN_MANAGE_API_KEYS", "PERM_ADMIN_MANAGE_SETTINGS",
                        "PERM_ADMIN_AUDIT_CHATS", "PERM_ADMIN_MANAGE_ATTACHMENTS", "PERM_ADMIN_REVIEW_FEEDBACK",
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_MANAGE_RAG,
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_EDIT_SETTINGS,
                        com.hnp.privatechatbot.service.ChatbotDelegationService.AUTHORITY_BOT_AUDIT_CHATS)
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
                .defaultSuccessUrl("/chat", true)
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
            )
            .csrf(csrf -> csrf
                .ignoringRequestMatchers("/api/**")
            );

        return http.build();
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
