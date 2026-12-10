package com.hnp.privatechatbot.config;

import com.hnp.privatechatbot.security.ActiveDirectoryCustomAuthenticationProvider;
import com.hnp.privatechatbot.security.LockoutAuthenticationManager;
import com.hnp.privatechatbot.security.LoginAttempts;
import com.hnp.privatechatbot.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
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
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.util.Map;

/**
 * Spring Security configuration mirroring the authentication architecture of {@code file-management}.
 *
 * <p>Key architectural decisions:
 * <ul>
 *   <li><b>Provider order:</b> When Active Directory is enabled ({@code app.auth.ldap.activedirectory.enabled=true}),
 *       {@link ActiveDirectoryCustomAuthenticationProvider} is tried first and {@link DaoAuthenticationProvider}
 *       second. During an AD outage or for local-only accounts, fallback to local BCrypt authentication is automatic.</li>
 *   <li><b>Brute-force lockout:</b> {@link LockoutAuthenticationManager} wraps the provider chain with
 *       {@link LoginAttempts} so repeated wrong passwords lock the username temporarily and redirect to
 *       {@code /login?locked=true}.</li>
 *   <li><b>Circular dependency avoidance:</b> {@link PasswordEncoder} is defined in {@link AppConfig}.</li>
 *   <li><b>Filtered RequestCache:</b> Only genuine browser GET page navigations are stored for post-login
 *       replay — never AJAX/JSON {@code /api/**} requests or static asset requests.</li>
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

    public SecurityConfig(UserService userService,
                          PasswordEncoder passwordEncoder,
                          ActiveDirectoryCustomAuthenticationProvider activeDirectoryCustomAuthenticationProvider,
                          AuthProperties authProperties) {
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.activeDirectoryCustomAuthenticationProvider = activeDirectoryCustomAuthenticationProvider;
        this.activeDirectoryEnabled = authProperties.ldap().activedirectory().enabled();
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
            .authorizeHttpRequests(auth -> auth
                // Permit all bundled static assets and WebJars for 100% offline UI rendering
                .requestMatchers("/css/**", "/js/**", "/images/**", "/fonts/**", "/webjars/**").permitAll()
                .requestMatchers("/login", "/error").permitAll()
                // System-wide user and department management is restricted strictly to ROLE_ADMIN
                .requestMatchers("/admin/users/**", "/admin/departments/**").hasRole("ADMIN")
                // Dashboard, chatbots, and RAG knowledge base documents allow both ROLE_ADMIN and scoped ROLE_DEPT_ADMIN
                .requestMatchers("/admin", "/admin/", "/admin/chatbots/**", "/admin/documents/**").hasAnyRole("ADMIN", "DEPT_ADMIN")
                .requestMatchers("/admin/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            )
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

    /**
     * Maps {@link LockedException} to {@code /login?locked=true} so locked users receive an explicit
     * cooldown notice while all other authentication failures receive the generic error parameter.
     */
    private static AuthenticationFailureHandler loginFailureHandler() {
        ExceptionMappingAuthenticationFailureHandler handler = new ExceptionMappingAuthenticationFailureHandler();
        handler.setExceptionMappings(Map.of(LockedException.class.getName(), "/login?locked=true"));
        handler.setDefaultFailureUrl("/login?error=true");
        return handler;
    }

    /**
     * Remembers only genuine browser GET page navigations for post-login replay, preventing
     * background AJAX calls or asset requests from hijacking the post-login destination.
     */
    private static RequestCache pageOnlyRequestCache() {
        RequestMatcher pageNavigation = new AndRequestMatcher(
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/**"),
                new NegatedRequestMatcher(new OrRequestMatcher(
                        PathPatternRequestMatcher.pathPattern("/api/**"),
                        PathPatternRequestMatcher.pathPattern("/webjars/**"),
                        PathPatternRequestMatcher.pathPattern("/css/**"),
                        PathPatternRequestMatcher.pathPattern("/js/**"),
                        PathPatternRequestMatcher.pathPattern("/images/**"),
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
