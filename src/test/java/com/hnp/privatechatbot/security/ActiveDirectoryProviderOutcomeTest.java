package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.config.AuthProperties;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AccountStatusException;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.ldap.userdetails.LdapUserDetailsImpl;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies post-bind authorization and exception outcomes of
 * {@link ActiveDirectoryCustomAuthenticationProvider} so {@code ProviderManager}
 * either stops immediately (disabled user) or falls through to local database
 * authentication (local-only user, AD outage).
 */
class ActiveDirectoryProviderOutcomeTest {

    private UserService userService;
    private ActiveDirectoryCustomAuthenticationProvider provider;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        provider = new ActiveDirectoryCustomAuthenticationProvider(
                userService,
                AuthProperties.defaults().withActiveDirectory(
                        new AuthProperties.ActiveDirectory(true, "site.test", "ldaps://dc1.site.test:636",
                                null, null, null, null, null, null, null)));
        provider.useDelegate(directoryThatAccepts());
    }

    @Test
    @DisplayName("Enabled user with loginType=ANY (0) signs in with local database roles")
    void enabledAnyAccountIsSignedIn() {
        localRow("h.x", User.LOGIN_TYPE_ANY, true);

        Authentication result = provider.authenticate(login("h.x"));

        assertThat(result.isAuthenticated()).isTrue();
        assertThat(result.getPrincipal()).isInstanceOf(UserPrincipal.class);
        assertThat(result.getAuthorities()).extracting(Object::toString).contains("ROLE_USER");
    }

    @Test
    @DisplayName("Enabled user with loginType=AD_ONLY (2) signs in via Active Directory")
    void directoryOnlyAccountIsSignedIn() {
        localRow("h.x", User.LOGIN_TYPE_AD_ONLY, true);

        assertThat(provider.authenticate(login("h.x")).isAuthenticated()).isTrue();
    }

    @Test
    @DisplayName("Disabled user throws DisabledException (AccountStatusException) to halt ProviderManager chain")
    void disabledAccountStopsTheChain() {
        localRow("h.x", User.LOGIN_TYPE_ANY, false);

        assertThatThrownBy(() -> provider.authenticate(login("h.x")))
                .isInstanceOf(DisabledException.class)
                .isInstanceOf(AccountStatusException.class);
    }

    @Test
    @DisplayName("Local-only user (loginType=1) throws BadCredentialsException so DaoAuthenticationProvider runs next")
    void localOnlyAccountIsLeftToLocalProvider() {
        localRow("h.x", User.LOGIN_TYPE_LOCAL_ONLY, true);

        assertThatThrownBy(() -> provider.authenticate(login("h.x")))
                .isInstanceOf(BadCredentialsException.class)
                .isNotInstanceOf(AccountStatusException.class);
    }

    @Test
    @DisplayName("AD user without a matching local database record is rejected with BadCredentialsException")
    void unknownAccountIsRefused() {
        when(userService.createUserDetailsFromUser(anyString()))
                .thenThrow(new UsernameNotFoundException("not found"));

        assertThatThrownBy(() -> provider.authenticate(login("stranger")))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    @DisplayName("Wrong AD password propagates BadCredentialsException")
    void wrongPasswordPassesThrough() {
        provider.useDelegate(directoryThatThrows(new BadCredentialsException("bad password")));

        assertThatThrownBy(() -> provider.authenticate(login("h.x")))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    @DisplayName("Unreachable AD translates InternalAuthenticationServiceException to AuthenticationServiceException so local admin login continues working")
    void outageDoesNotLockOutLocalAccounts() {
        provider.useDelegate(directoryThatThrows(new InternalAuthenticationServiceException("connect timed out")));

        assertThatThrownBy(() -> provider.authenticate(login("admin")))
                .isInstanceOf(AuthenticationServiceException.class)
                .isNotInstanceOf(InternalAuthenticationServiceException.class)
                .isNotInstanceOf(AccountStatusException.class);
    }

    @Test
    @DisplayName("When AD is disabled/unconfigured, authenticate() returns null so local provider decides")
    void notConfiguredMeansNoOpinion() {
        provider.useDelegate(null);

        assertThat(provider.authenticate(login("h.x"))).isNull();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static Authentication login(String username) {
        return new UsernamePasswordAuthenticationToken(username, "secret");
    }

    private static AuthenticationProvider directoryThatAccepts() {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication auth) {
                LdapUserDetailsImpl.Essence essence = new LdapUserDetailsImpl.Essence();
                essence.setUsername(auth.getName());
                essence.setDn("cn=" + auth.getName() + ",dc=site,dc=test");
                return new UsernamePasswordAuthenticationToken(essence.createUserDetails(), null, List.of());
            }

            @Override
            public boolean supports(Class<?> authentication) {
                return true;
            }
        };
    }

    private static AuthenticationProvider directoryThatThrows(RuntimeException failure) {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication auth) {
                throw failure;
            }

            @Override
            public boolean supports(Class<?> authentication) {
                return true;
            }
        };
    }

    private void localRow(String username, int loginType, boolean enabled) {
        UserPrincipal details = new UserPrincipal(
                10L,
                username,
                "$2a$hash",
                enabled,
                loginType,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        when(userService.createUserDetailsFromUser(username)).thenReturn(details);
    }
}
