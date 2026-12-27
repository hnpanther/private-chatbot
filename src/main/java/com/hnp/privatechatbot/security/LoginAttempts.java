package com.hnp.privatechatbot.security;

import com.hnp.privatechatbot.config.AuthProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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

    /** Most usernames with failures below the limit. The oldest one is dropped first. */
    static final int REMEMBERED = 10_000;

    /**
     * Most locked usernames. Filling it takes as many password checks as this number times the failure limit, so a
     * flood cannot release a locked account within the lock time.
     */
    static final int LOCKED = 20_000;

    /** Longest username that can exist. A longer one never signs in, so it is not remembered. */
    static final int LONGEST_NAME = 100;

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

    /** Both maps are ordered by the last failure, so expired entries are always at the front. Guarded by {@code this}. */
    private final Map<String, Entry> open = new LinkedHashMap<>();
    private final Map<String, Entry> locked = new LinkedHashMap<>();
    private final Clock clock;
    private final int maxFailures;
    private final Duration lock;

    public LoginAttempts(Clock clock, AuthProperties authProperties) {
        this.clock = clock;
        this.maxFailures = authProperties.lockout().maxFailedAttempts();
        this.lock = Duration.ofMinutes(authProperties.lockout().lockMinutes());
    }

    /** Returns true if the given username is currently locked out. */
    public synchronized boolean isLocked(String username) {
        Entry state = find(key(username));
        return state != null && state.lockedAt(Instant.now(clock));
    }

    /**
     * Records a failed password attempt for the username and locks it once {@code maxFailures} is reached.
     *
     * @return true if this failure caused the username to transition into the locked state
     */
    public synchronized boolean failed(String username, String address) {
        String name = key(username);
        if (name.length() > LONGEST_NAME) {
            return false;
        }
        Instant now = Instant.now(clock);
        forgetExpired(open, now);
        forgetExpired(locked, now);
        Entry previous = find(name);
        boolean afresh = previous == null || previous.lastFailure().plus(lock).isBefore(now);
        int failures = afresh ? 1 : previous.failures() + 1;
        Entry state = new Entry(
                name,
                typed(username),
                failures,
                now,
                failures >= maxFailures ? now.plus(lock) : null,
                afresh ? 0 : previous.refusedWhileLocked(),
                withAddress(afresh ? List.of() : previous.addresses(), address));
        open.remove(name);
        locked.remove(name);
        boolean isLocked = state.lockedUntil() != null;
        remember(isLocked ? locked : open, isLocked ? LOCKED : REMEMBERED, state);
        if (failures == maxFailures) {
            log.warn("Sign-in locked for {} minutes after {} failed attempts: username=[{}] address=[{}]",
                    lock.toMinutes(), maxFailures, name, address);
        }
        return failures == maxFailures;
    }

    /** Records an attempt made while the username was already locked (does not extend lock duration). */
    public synchronized void refused(String username, String address) {
        locked.computeIfPresent(key(username), (name, previous) -> new Entry(
                name,
                previous.username(),
                previous.failures(),
                previous.lastFailure(),
                previous.lockedUntil(),
                previous.refusedWhileLocked() + 1,
                withAddress(previous.addresses(), address)));
    }

    /** Clears all recorded failures for the username after a successful sign-in. */
    public synchronized void succeeded(String username) {
        remove(key(username));
    }

    /** Administratively unlocks a username early, clearing its failure counter. */
    public synchronized boolean unlock(String username) {
        Entry removed = remove(key(username));
        return removed != null && isCurrent(removed, Instant.now(clock));
    }

    /** Returns the active failure/lockout entry for a username, or null if none is active. */
    public synchronized Entry entryFor(String username) {
        Entry state = find(key(username));
        return state != null && isCurrent(state, Instant.now(clock)) ? state : null;
    }

    /** Lists all currently active failure or lockout entries, ordered by most recent failure first. */
    public synchronized List<Entry> current() {
        Instant now = Instant.now(clock);
        List<Entry> current = new ArrayList<>();
        for (Map<String, Entry> states : List.of(locked, open)) {
            for (Entry state : states.values()) {
                if (isCurrent(state, now)) {
                    current.add(state);
                }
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

    private Entry find(String name) {
        Entry state = locked.get(name);
        return state != null ? state : open.get(name);
    }

    private Entry remove(String name) {
        Entry state = locked.remove(name);
        return state != null ? state : open.remove(name);
    }

    private static void remember(Map<String, Entry> states, int limit, Entry state) {
        states.put(state.key(), state);
        if (states.size() > limit) {
            states.remove(states.keySet().iterator().next());
        }
    }

    /** Stops at the first entry that is still needed, so one failure never scans the whole map. */
    private void forgetExpired(Map<String, Entry> states, Instant now) {
        var oldest = states.values().iterator();
        while (oldest.hasNext() && !isCurrent(oldest.next(), now)) {
            oldest.remove();
        }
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
