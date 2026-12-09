package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.config.AuthProperties;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.UserService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.ldap.authentication.ad.ActiveDirectoryLdapAuthenticationProvider;
import org.springframework.security.ldap.userdetails.LdapUserDetails;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Authenticates credentials against Enterprise Active Directory (LDAP / LDAPS) and maps
 * the verified identity onto a pre-provisioned local {@link User} record for role and
 * department authorization.
 *
 * <p>Mirrors the hardened Active Directory provider design of {@code file-management}:
 * <ul>
 *   <li><b>Multi-controller failover:</b> {@code url} accepts multiple domain controllers
 *       separated by spaces or commas and normalizes them into JNDI's space-separated failover format.</li>
 *   <li><b>Bounded timeouts:</b> {@code connect-timeout-ms} and {@code read-timeout-ms} prevent hung
 *       controllers from stalling login threads for OS TCP timeout durations.</li>
 *   <li><b>Custom LDAPS truststore:</b> self-signed DC certificates or private CA roots can be pinned
 *       via {@link LdapTrustStoreSocketFactory} without altering JVM {@code cacerts}.</li>
 *   <li><b>Load-balancer hostname toggle:</b> {@code verify-hostname=false} disables endpoint hostname
 *       matching only when a pinning truststore is present (refused otherwise).</li>
 *   <li><b>Graceful outage fallback:</b> an unreachable AD server throws {@link AuthenticationServiceException}
 *       instead of {@link InternalAuthenticationServiceException} so {@code ProviderManager} still tries
 *       local database authentication — keeping local admin accounts accessible during AD outages.</li>
 *   <li><b>Per-user loginType enforcement:</b> respects {@link User#LOGIN_TYPE_ANY} (0),
 *       {@link User#LOGIN_TYPE_LOCAL_ONLY} (1), and {@link User#LOGIN_TYPE_AD_ONLY} (2).</li>
 * </ul>
 */
@Component
@Slf4j
public class ActiveDirectoryCustomAuthenticationProvider implements AuthenticationProvider {

    private final String domain;
    private final String url;
    private final boolean enabled;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final String trustStore;
    private final String trustStorePassword;
    private final String trustStoreType;
    private final boolean verifyHostname;
    private final boolean verifyCertificate;

    private final UserService userService;

    /** Normalized space-separated JNDI provider URL list. */
    private String providerUrl;

    /** Underlying Spring Security AD provider built once at startup; null when AD is disabled. */
    private AuthenticationProvider delegate;

    public ActiveDirectoryCustomAuthenticationProvider(UserService userService, AuthProperties authProperties) {
        AuthProperties.ActiveDirectory settings = authProperties.ldap().activedirectory();
        this.domain = settings.domain();
        this.url = settings.url();
        this.enabled = settings.enabled();
        this.connectTimeoutMs = settings.connectTimeoutMs();
        this.readTimeoutMs = settings.readTimeoutMs();
        this.trustStore = settings.truststore();
        this.trustStorePassword = settings.truststorePassword();
        this.trustStoreType = settings.truststoreType();
        this.verifyHostname = settings.verifyHostname();
        this.verifyCertificate = settings.verifyCertificate();
        this.userService = userService;
    }

    /**
     * Validates TLS/JNDI settings and builds the delegate AD provider once on application startup.
     */
    @PostConstruct
    void prepare() {
        if (!enabled) {
            return;
        }
        providerUrl = providerUrlOf(url);
        if (providerUrl.isEmpty()) {
            log.warn("Active Directory is enabled but no URL is configured; every login will fall through to the local database");
            return;
        }
        for (String server : providerUrl.split(" ")) {
            if (server.startsWith("ldap://")) {
                log.warn("Active Directory server {} uses plain ldap:// — passwords cross the network unencrypted; prefer ldaps://", server);
            }
        }
        if (!verifyCertificate) {
            LdapTrustStoreSocketFactory.configureTrustAll();
            System.setProperty("com.sun.jndi.ldap.object.disableEndpointIdentification", "true");
            log.warn("Active Directory TLS verifies NOTHING (verify-certificate=false): connections are encrypted "
                    + "to whichever server answers without identity verification. Configure a truststore in production.");
        } else if (trustStore != null && !trustStore.isBlank()) {
            LdapTrustStoreSocketFactory.configure(Path.of(trustStore), trustStorePassword, trustStoreType);
            log.info("Active Directory TLS truststore loaded: {} ({})", trustStore, trustStoreType);
        }

        if (verifyCertificate && !verifyHostname) {
            if (!LdapTrustStoreSocketFactory.isConfigured()) {
                throw new IllegalStateException(
                        "app.auth.ldap.activedirectory.verify-hostname=false requires a truststore: "
                                + "without one the server's identity would be checked by nothing at all");
            }
            System.setProperty("com.sun.jndi.ldap.object.disableEndpointIdentification", "true");
            log.warn("Active Directory hostname verification is disabled; servers are identified solely by the configured truststore");
        }

        log.info("Active Directory authentication ready: domain={}, servers={}, connectTimeout={}ms, readTimeout={}ms",
                domain, providerUrl, connectTimeoutMs, readTimeoutMs);
        delegate = newDelegate();
    }

    private ActiveDirectoryLdapAuthenticationProvider newDelegate() {
        String effectiveDomain = (domain == null || domain.isBlank()) ? null : domain.trim();
        ActiveDirectoryLdapAuthenticationProvider provider =
                new ActiveDirectoryLdapAuthenticationProvider(
                        effectiveDomain,
                        providerUrl != null ? providerUrl : providerUrlOf(url));
        // Convert AD sub-error codes (expired password, locked AD account, disabled AD user) into specific exceptions
        provider.setConvertSubErrorCodesToExceptions(true);
        provider.setContextEnvironmentProperties(contextEnvironment());
        return provider;
    }

    /** Package-private test seam allowing unit tests to stub the directory bind. */
    void useDelegate(AuthenticationProvider delegate) {
        this.delegate = delegate;
    }

    /** Normalizes comma- or whitespace-delimited server URLs into JNDI's space-separated failover string. */
    static String providerUrlOf(String configured) {
        if (configured == null) {
            return "";
        }
        return Arrays.stream(configured.trim().split("[\\s,]+"))
                .filter(server -> !server.isBlank())
                .collect(Collectors.joining(" "));
    }

    /** Builds the JNDI context environment properties applied to every LDAP bind. */
    Map<String, Object> contextEnvironment() {
        Map<String, Object> env = new HashMap<>();
        env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(connectTimeoutMs));
        env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(readTimeoutMs));
        if (LdapTrustStoreSocketFactory.isConfigured()) {
            env.put("java.naming.ldap.factory.socket", LdapTrustStoreSocketFactory.class.getName());
        }
        return env;
    }

    /**
     * Binds against Active Directory and resolves local roles and login restrictions.
     *
     * <ul>
     *   <li>{@link DisabledException} stops {@code ProviderManager} immediately for disabled local accounts.</li>
     *   <li>{@link BadCredentialsException} on wrong password, unknown local account, or local-only account
     *       allows {@code ProviderManager} to proceed to {@code DaoAuthenticationProvider}.</li>
     *   <li>{@link AuthenticationServiceException} when AD is unreachable allows local accounts to keep signing in.</li>
     * </ul>
     */
    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        log.debug("Entering ActiveDirectoryCustomAuthenticationProvider");
        if (delegate == null) {
            // Active Directory is not enabled/configured; defer completely to local DaoAuthenticationProvider
            return null;
        }

        String username = authentication.getName();
        String password = authentication.getCredentials() != null ? authentication.getCredentials().toString() : "";

        Authentication bound;
        try {
            bound = delegate.authenticate(new UsernamePasswordAuthenticationToken(username, password));
        } catch (InternalAuthenticationServiceException e) {
            log.error("Active Directory is unreachable; local accounts can still sign in. username={}", username, e);
            throw new AuthenticationServiceException("Active Directory is unreachable", e);
        }

        if (bound == null || !bound.isAuthenticated()) {
            throw new BadCredentialsException("Active Directory did not authenticate " + username);
        }

        String resolvedUsername = (bound.getPrincipal() instanceof LdapUserDetails ldapUser)
                ? ldapUser.getUsername()
                : bound.getName();
        log.debug("Active Directory authenticated username={}", resolvedUsername);

        UserPrincipal userDetails;
        try {
            userDetails = userService.createUserDetailsFromUser(resolvedUsername);
        } catch (UsernameNotFoundException e) {
            log.warn("Active Directory authenticated '{}' but no matching local account exists in this application", resolvedUsername);
            throw new BadCredentialsException("No local account for: " + resolvedUsername);
        }

        if (userDetails.getLoginType() != User.LOGIN_TYPE_ANY
                && userDetails.getLoginType() != User.LOGIN_TYPE_AD_ONLY) {
            log.info("Active Directory authenticated '{}' but account is restricted to local password only; deferring to local provider", username);
            throw new BadCredentialsException("Account is restricted to local password: " + username);
        }

        if (!userDetails.isEnabled()) {
            log.warn("Active Directory authenticated '{}' but local account is disabled", username);
            throw new DisabledException("Account is disabled: " + username);
        }

        return new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
    }
}
