package com.hnp.privatechatbot.security;

import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.WebAuthenticationDetails;

/**
 * Decorator around Spring Security's {@link AuthenticationManager} enforcing {@link LoginAttempts}
 * lockout rules across both Active Directory and local database authentication providers.
 *
 * <p>Key guarantees:
 * <ul>
 *   <li>Locked usernames are rejected immediately with {@link LockedException} before contacting
 *       Active Directory or computing BCrypt hashes.</li>
 *   <li>Only {@link BadCredentialsException} increments the failure counter; disabled accounts or
 *       unreachable Active Directory outages are never counted as wrong passwords.</li>
 *   <li>A successful sign-in clears any prior failed attempt count for that username.</li>
 * </ul>
 */
public class LockoutAuthenticationManager implements AuthenticationManager {

    private final AuthenticationManager delegate;
    private final LoginAttempts attempts;

    public LockoutAuthenticationManager(AuthenticationManager delegate, LoginAttempts attempts) {
        this.delegate = delegate;
        this.attempts = attempts;
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        String username = authentication.getName();
        if (attempts.isLocked(username)) {
            attempts.refused(username, addressOf(authentication));
            throw new LockedException("Too many failed sign-in attempts; try again later");
        }
        try {
            Authentication authenticated = delegate.authenticate(authentication);
            attempts.succeeded(username);
            return authenticated;
        } catch (BadCredentialsException wrongPassword) {
            attempts.failed(username, addressOf(authentication));
            throw wrongPassword;
        }
    }

    private static String addressOf(Authentication authentication) {
        return authentication.getDetails() instanceof WebAuthenticationDetails details
                ? details.getRemoteAddress()
                : null;
    }
}
