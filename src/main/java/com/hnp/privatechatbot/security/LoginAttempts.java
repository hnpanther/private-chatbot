package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.config.AuthProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks consecutive failed sign-in attempts per username and enforces temporary lockouts.
 *
 * <p>After {@code app.auth.lockout.max-failed-attempts} consecutive wrong passwords for a username,
 * further login attempts for that name are rejected for {@code lock-minutes} — even if the right
 * password is supplied — protecting both local BCrypt hashes and Enterprise Active Directory
 * accounts from brute-force attacks.
 *
 * <p>Counts are tracked case-insensitively in memory for any typed username (whether or not a real
 * account exists) so lockout behavior never reveals valid usernames.
 */
@Component
@Slf4j
public class LoginAttempts {

    /** Upper bound on tracked usernames before expired records are swept to prevent memory floods. */
    private static final int REMEMBERED = 10_000;

    /** Maximum recent distinct client IP addresses retained per username. */
    static final int ADDRESSES = 5;

    /** Maximum display length for an untrusted typed username. */
    private static final int SHOWN_NAME = 160;

    /**
     * Immutable snapshot of failure and lock state for a single case-folded username.
     */
    public record Entry(String key,
                        String username,
                        int failures,
                        Instant lastFailure,
                        Instant lockedUntil,
                        int refusedWhileLocked,
                        List<String> addresses) {
        public Entry {
            addresses = List.copyOf(addresses);
        }

        /** Returns true if this username is actively locked at the given instant. */
        public boolean lockedAt(Instant now) {
            return lockedUntil != null && lockedUntil.isAfter(now);
        }
    }

    private final Map<String, Entry> states = new ConcurrentHashMap<>();
    private final Clock clock;
    private final int maxFailures;
    private final Duration lock;

    public LoginAttempts(Clock clock, AuthProperties authProperties) {
        this.clock = clock;
        this.maxFailures = authProperties.lockout().maxFailedAttempts();
        this.lock = Duration.ofMinutes(authProperties.lockout().lockMinutes());
    }

    /** Returns true if the given username is currently locked out. */
    public boolean isLocked(String username) {
        Entry state = states.get(key(username));
        return state != null && state.lockedAt(Instant.now(clock));
    }

    /**
     * Records a failed password attempt for the username and locks it once {@code maxFailures} is reached.
     *
     * @return true if this failure caused the username to transition into the locked state
     */
    public boolean failed(String username, String address) {
        Instant now = Instant.now(clock);
        Entry state = states.compute(key(username), (name, previous) -> {
            boolean afresh = previous == null || previous.lastFailure().plus(lock).isBefore(now);
            int failures = afresh ? 1 : previous.failures() + 1;
            return new Entry(
                    name,
                    typed(username),
                    failures,
                    now,
                    failures >= maxFailures ? now.plus(lock) : null,
                    afresh ? 0 : previous.refusedWhileLocked(),
                    withAddress(afresh ? List.of() : previous.addresses(), address));
        });
        if (state.failures() == maxFailures) {
            log.warn("Sign-in locked for {} minutes after {} failed attempts: username=[{}] address=[{}]",
                    lock.toMinutes(), maxFailures, key(username), address);
        }
        if (states.size() > REMEMBERED) {
            forgetExpired(now);
        }
        return state.failures() == maxFailures;
    }

    /** Records an attempt made while the username was already locked (does not extend lock duration). */
    public void refused(String username, String address) {
        states.computeIfPresent(key(username), (name, previous) -> new Entry(
                name,
                previous.username(),
                previous.failures(),
                previous.lastFailure(),
                previous.lockedUntil(),
                previous.refusedWhileLocked() + 1,
                withAddress(previous.addresses(), address)));
    }

    /** Clears all recorded failures for the username after a successful sign-in. */
    public void succeeded(String username) {
        states.remove(key(username));
    }

    /** Administratively unlocks a username early, clearing its failure counter. */
    public boolean unlock(String username) {
        Entry removed = states.remove(key(username));
        return removed != null && isCurrent(removed, Instant.now(clock));
    }

    /** Returns the active failure/lockout entry for a username, or null if none is active. */
    public Entry entryFor(String username) {
        Entry state = states.get(key(username));
        return state != null && isCurrent(state, Instant.now(clock)) ? state : null;
    }

    /** Lists all currently active failure or lockout entries, ordered by most recent failure first. */
    public List<Entry> current() {
        Instant now = Instant.now(clock);
        List<Entry> current = new ArrayList<>();
        for (Entry state : states.values()) {
            if (isCurrent(state, now)) {
                current.add(state);
            }
        }
        current.sort(Comparator.comparing(Entry::lastFailure).reversed()
                .thenComparing(Entry::key));
        return current;
    }

    public int maxFailures() {
        return maxFailures;
    }

    public Duration lockDuration() {
        return lock;
    }

    private boolean isCurrent(Entry state, Instant now) {
        return state.lockedAt(now) || !state.lastFailure().plus(lock).isBefore(now);
    }

    private void forgetExpired(Instant now) {
        states.entrySet().removeIf(entry ->
                entry.getValue().lastFailure().plus(lock).isBefore(now)
                        && (entry.getValue().lockedUntil() == null || entry.getValue().lockedUntil().isBefore(now)));
    }

    private static List<String> withAddress(List<String> addresses, String address) {
        if (address == null || address.isBlank()) {
            return addresses;
        }
        List<String> latest = new ArrayList<>(ADDRESSES);
        latest.add(address);
        for (String earlier : addresses) {
            if (latest.size() == ADDRESSES) {
                break;
            }
            if (!earlier.equals(address)) {
                latest.add(earlier);
            }
        }
        return latest;
    }

    private static String typed(String username) {
        String typed = username == null ? "" : username.trim();
        return typed.length() > SHOWN_NAME ? typed.substring(0, SHOWN_NAME) + "…" : typed;
    }

    static String key(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }
}
