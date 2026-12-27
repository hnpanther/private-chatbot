package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.entity.ApiKey;
import com.hnp.privatechatbot.service.ApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Stateless authentication filter turning a valid {@code Authorization: Bearer pck_...} or
 * {@code X-API-Key: pck_...} header into a Spring Security authentication carrying
 * {@code ROLE_EXTERNAL_API_KEY}.
 *
 * <p>Follows {@code file-management}'s {@code ApiKeyAuthenticationFilter} discipline:
 * <ul>
 *   <li>Does not overwrite an already-authenticated session principal.</li>
 *   <li>Never writes error responses directly — missing or invalid keys leave the context
 *       unauthenticated so Spring Security's configured entry point returns a clean JSON 401.</li>
 * </ul>
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    public static final String AUTHORITY_EXTERNAL_API_KEY = "ROLE_EXTERNAL_API_KEY";
    public static final String HEADER_X_API_KEY = "X-API-Key";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String APIKEY_PREFIX = "apikey ";

    private final ApiKeyService apiKeyService;
    private final boolean enabled;

    /** @param enabled {@code app.external-rag.enabled}. When false, every external route answers 404. */
    public ApiKeyAuthenticationFilter(ApiKeyService apiKeyService, boolean enabled) {
        this.apiKeyService = apiKeyService;
        this.enabled = enabled;
    }

    /** Keys are valid for the external API only and never become the principal of a page. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.equals("/api/v1/external") && !path.startsWith("/api/v1/external/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!enabled) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json");
            response.getWriter().write("{\"success\":false,\"error\":\"The external API is disabled on this server\"}");
            return;
        }
        if (SecurityContextHolder.getContext().getAuthentication() == null && apiKeyService != null) {
            extractCandidateToken(request)
                    .flatMap(apiKeyService::authenticate)
                    .ifPresent(this::authenticateContext);
        }
        filterChain.doFilter(request, response);
    }

    private Optional<String> extractCandidateToken(HttpServletRequest request) {
        String xApiKey = request.getHeader(HEADER_X_API_KEY);
        if (xApiKey != null && !xApiKey.isBlank()) {
            return Optional.of(xApiKey.trim());
        }
        String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (auth == null || auth.isBlank()) {
            return Optional.empty();
        }
        String trimmed = auth.trim();
        if (trimmed.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return Optional.of(trimmed.substring(BEARER_PREFIX.length()).trim());
        }
        if (trimmed.regionMatches(true, 0, APIKEY_PREFIX, 0, APIKEY_PREFIX.length())) {
            return Optional.of(trimmed.substring(APIKEY_PREFIX.length()).trim());
        }
        return Optional.empty();
    }

    private void authenticateContext(ApiKey key) {
        var auth = UsernamePasswordAuthenticationToken.authenticated(
                "apikey:" + key.getKeyId(),
                null,
                List.of(new SimpleGrantedAuthority(AUTHORITY_EXTERNAL_API_KEY))
        );
        SecurityContextHolder.getContext().setAuthentication(auth);
    }
}
