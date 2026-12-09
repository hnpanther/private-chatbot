package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.config.AuthProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link LoginAttempts} and {@link LockoutAuthenticationManager}
 * using a deterministic controllable {@link Clock}.
 */
class LoginAttemptsAndLockoutTest {

    private AtomicReference<Instant> currentInstant;
    private LoginAttempts attempts;

    @BeforeEach
    void setUp() {
        currentInstant = new AtomicReference<>(Instant.parse("2026-12-09T12:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("Asia/Tehran");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return currentInstant.get();
            }
        };
        AuthProperties props = new AuthProperties(null, new AuthProperties.Lockout(3, 15));
        attempts = new LoginAttempts(mutableClock, props);
    }

    @Test
    @DisplayName("Username locks case-insensitively on reaching maxFailedAttempts and unlocks after lockMinutes")
    void locksOnThresholdAndExpiresAfterCooldown() {
        assertThat(attempts.failed("Alice", "10.0.0.1")).isFalse();
        assertThat(attempts.failed("alice", "10.0.0.2")).isFalse();
        assertThat(attempts.isLocked("ALICE")).isFalse();

        assertThat(attempts.failed("ALICE", "10.0.0.3")).isTrue();
        assertThat(attempts.isLocked("alice")).isTrue();

        // Advance clock by 14 minutes — still locked
        currentInstant.updateAndGet(t -> t.plus(Duration.ofMinutes(14)));
        assertThat(attempts.isLocked("alice")).isTrue();

        // Advance past 15 minutes — lock has expired
        currentInstant.updateAndGet(t -> t.plus(Duration.ofMinutes(2)));
        assertThat(attempts.isLocked("alice")).isFalse();
    }

    @Test
    @DisplayName("LockoutAuthenticationManager short-circuits locked username without calling underlying providers")
    void managerShortCircuitsLockedUsername() {
        AuthenticationManager delegate = mock(AuthenticationManager.class);
        when(delegate.authenticate(any())).thenThrow(new BadCredentialsException("wrong"));
        LockoutAuthenticationManager manager = new LockoutAuthenticationManager(delegate, attempts);

        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken("bob", "bad");
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> manager.authenticate(token)).isInstanceOf(BadCredentialsException.class);
        }

        reset(delegate);
        assertThatThrownBy(() -> manager.authenticate(new UsernamePasswordAuthenticationToken("bob", "correct")))
                .isInstanceOf(LockedException.class);
        verifyNoInteractions(delegate);
    }

    @Test
    @DisplayName("DisabledException and directory outages do not increment wrong-password failure count")
    void nonCredentialFailuresAreNotCounted() {
        AuthenticationManager delegate = mock(AuthenticationManager.class);
        when(delegate.authenticate(any()))
                .thenThrow(new DisabledException("disabled"))
                .thenThrow(new AuthenticationServiceException("AD unreachable"));
        LockoutAuthenticationManager manager = new LockoutAuthenticationManager(delegate, attempts);

        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken("carol", "pass");
        assertThatThrownBy(() -> manager.authenticate(token)).isInstanceOf(DisabledException.class);
        assertThatThrownBy(() -> manager.authenticate(token)).isInstanceOf(AuthenticationServiceException.class);

        assertThat(attempts.entryFor("carol")).isNull();
    }

    @Test
    @DisplayName("Successful sign-in or administrative unlock resets accumulated failures")
    void successAndAdminUnlockClearFailures() {
        AuthenticationManager delegate = mock(AuthenticationManager.class);
        Authentication okAuth = new UsernamePasswordAuthenticationToken("dave", null, List.of());
        when(delegate.authenticate(any()))
                .thenThrow(new BadCredentialsException("wrong"))
                .thenReturn(okAuth);
        LockoutAuthenticationManager manager = new LockoutAuthenticationManager(delegate, attempts);

        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken("dave", "attempt");
        assertThatThrownBy(() -> manager.authenticate(token)).isInstanceOf(BadCredentialsException.class);
        assertThat(attempts.entryFor("dave")).isNotNull();

        assertThat(manager.authenticate(token)).isSameAs(okAuth);
        assertThat(attempts.entryFor("dave")).isNull();

        // Lock another user and verify early admin unlock
        attempts.failed("eve", "10.0.0.9");
        attempts.failed("eve", "10.0.0.9");
        attempts.failed("eve", "10.0.0.9");
        assertThat(attempts.isLocked("eve")).isTrue();
        assertThat(attempts.unlock("EVE")).isTrue();
        assertThat(attempts.isLocked("eve")).isFalse();
    }
}
