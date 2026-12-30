package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Resolves and enforces the 3-tier hierarchical token consumption quota for every user:
 *
 * <ol>
 *   <li><b>User Override ({@code user.dailyTokenLimit} / {@code user.monthlyTokenLimit}):</b>
 *       {@code -1} = explicitly unlimited; {@code > 0} = user-specific limit; {@code null} = inherit from group.</li>
 *   <li><b>Group / Role Limit ({@code role.dailyTokenLimit} / {@code role.monthlyTokenLimit}):</b>
 *       {@code ROLE_ADMIN} or any assigned role with {@code -1} = unlimited;
 *       if one or more roles specify {@code > 0}, the highest (most permissive) group limit applies;
 *       if all assigned roles have {@code null}, inherit from the global app setting.</li>
 *   <li><b>Global App Setting ({@link AppSettingService}):</b>
 *       Runtime-configurable system-wide daily and monthly fallback limits ({@code <= 0} = unlimited).</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TokenQuotaService {

    /** Snapshot of a user's resolved effective limits and current token usage. */
    public record QuotaSnapshot(
            long effectiveDailyLimit,     // <= 0 means unlimited
            long effectiveMonthlyLimit,   // <= 0 means unlimited
            long usedToday,
            long usedLast30Days,
            String dailySource,           // USER, GROUP, GLOBAL, UNLIMITED
            String monthlySource
    ) {}

    private final ChatMessageRepository messageRepository;
    private final AppSettingService appSettingService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TokenUsageLedgerService usageLedger;

    /** In-flight token reservations keyed by userId so concurrent turns cannot simultaneously exceed a cap (A18). */
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicLong> inFlightReserved =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Releases a per-user in-flight token reservation once the turn finishes or fails. */
    public final class Reservation implements AutoCloseable {
        private final Long userId;
        private final long reservedTokens;
        private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean(false);

        private Reservation(Long userId, long reservedTokens) {
            this.userId = userId;
            this.reservedTokens = reservedTokens;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true) && userId != null && reservedTokens > 0) {
                inFlightReserved.computeIfPresent(userId, (id, counter) -> {
                    long left = counter.addAndGet(-reservedTokens);
                    return left <= 0 ? null : counter;
                });
            }
        }
    }

    /** Atomically checks and reserves {@code estimatedTurnTokens} against the user's remaining daily/monthly budget (A18). */
    @Transactional(readOnly = true)
    public Reservation reserveQuota(User user, long estimatedTurnTokens) {
        if (user == null || user.getId() == null) {
            return new Reservation(null, 0L);
        }
        long reserve = Math.max(0L, estimatedTurnTokens);
        ResolvedLimit daily = resolveDailyLimit(user);
        ResolvedLimit monthly = resolveMonthlyLimit(user);
        if (daily.limit() <= 0 && monthly.limit() <= 0) {
            return new Reservation(user.getId(), 0L);
        }
        long inFlight = currentReserved(user.getId());
        if (daily.limit() > 0) {
            long usedToday = consumedTokensSince(user, LocalDate.now().atStartOfDay());
            if (usedToday + inFlight >= daily.limit()) {
                throw new QuotaExceededException(
                        "سقف مصرف توکن روزانه شما به پایان رسیده است (" + usedToday + " از " + daily.limit() + " توکن).");
            }
        }
        if (monthly.limit() > 0) {
            long usedMonthly = consumedTokensSince(user, LocalDate.now().minusDays(30).atStartOfDay());
            if (usedMonthly + inFlight >= monthly.limit()) {
                throw new QuotaExceededException(
                        "سقف مصرف توکن ماهانه شما به پایان رسیده است (" + usedMonthly + " از " + monthly.limit() + " توکن).");
            }
        }
        if (reserve > 0) {
            inFlightReserved.computeIfAbsent(user.getId(), id -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(reserve);
        }
        return new Reservation(user.getId(), reserve);
    }

    private long currentReserved(Long userId) {
        var counter = inFlightReserved.get(userId);
        return counter == null ? 0L : Math.max(0L, counter.get());
    }

    /** Combines surviving chat message counts and the immutable append-only ledger so deletion never refunds quota (A17). */
    private long consumedTokensSince(User user, LocalDateTime since) {
        if (user == null || user.getId() == null) {
            return 0L;
        }
        long fromMessages = messageRepository.sumUserConsumedTokensSince(user, since);
        long fromLedger = usageLedger != null ? usageLedger.sumUserTokensSince(user.getId(), since) : 0L;
        return Math.max(fromMessages, fromLedger);
    }

    /** Computes the user's effective limits and current usage without throwing. */
    @Transactional(readOnly = true)
    public QuotaSnapshot evaluate(User user) {
        ResolvedLimit daily = resolveDailyLimit(user);
        ResolvedLimit monthly = resolveMonthlyLimit(user);

        LocalDateTime startOfToday = LocalDate.now().atStartOfDay();
        LocalDateTime startOf30Days = LocalDate.now().minusDays(30).atStartOfDay();

        long usedToday = (user != null && user.getId() != null)
                ? consumedTokensSince(user, startOfToday) : 0L;

        long usedMonthly = (user != null && user.getId() != null)
                ? consumedTokensSince(user, startOf30Days)
                : 0L;

        return new QuotaSnapshot(
                daily.limit(),
                monthly.limit(),
                usedToday,
                usedMonthly,
                daily.source(),
                monthly.source()
        );
    }

    /**
     * Verifies that the user has remaining daily and monthly token budget; throws {@link QuotaExceededException}
     * if either effective cap has been reached.
     */
    @Transactional(readOnly = true)
    public void enforceQuota(User user) {
        if (user == null) {
            return;
        }
        ResolvedLimit daily = resolveDailyLimit(user);
        long inFlight = user.getId() != null ? currentReserved(user.getId()) : 0L;
        if (daily.limit() > 0) {
            long usedToday = consumedTokensSince(user, LocalDate.now().atStartOfDay());
            if (usedToday + inFlight >= daily.limit()) {
                log.info("Daily token quota exceeded for user={}: used={} / limit={} (source={})",
                        user.getUsername(), usedToday, daily.limit(), daily.source());
                throw new QuotaExceededException(
                        "سقف مصرف توکن روزانه شما به پایان رسیده است (" + usedToday + " از " + daily.limit() + " توکن).");
            }
        }

        ResolvedLimit monthly = resolveMonthlyLimit(user);
        if (monthly.limit() > 0) {
            long usedMonthly = consumedTokensSince(user, LocalDate.now().minusDays(30).atStartOfDay());
            if (usedMonthly + inFlight >= monthly.limit()) {
                log.info("Monthly token quota exceeded for user={}: used={} / limit={} (source={})",
                        user.getUsername(), usedMonthly, monthly.limit(), monthly.source());
                throw new QuotaExceededException(
                        "سقف مصرف توکن ماهانه شما به پایان رسیده است (" + usedMonthly + " از " + monthly.limit() + " توکن).");
            }
        }
    }

    private record ResolvedLimit(long limit, String source) {}

    private ResolvedLimit resolveDailyLimit(User user) {
        if (user.getDailyTokenLimit() != null) {
            if (user.getDailyTokenLimit() < 0) {
                return new ResolvedLimit(0L, "UNLIMITED_USER");
            }
            if (user.getDailyTokenLimit() > 0) {
                return new ResolvedLimit(user.getDailyTokenLimit(), "USER");
            }
        }
        if (user.hasRole("ROLE_ADMIN")) {
            return new ResolvedLimit(0L, "ADMIN_UNLIMITED");
        }
        if (user.getRoles() != null && !user.getRoles().isEmpty()) {
            boolean anyUnlimitedGroup = user.getRoles().stream()
                    .map(Role::getDailyTokenLimit)
                    .filter(Objects::nonNull)
                    .anyMatch(v -> v < 0);
            if (anyUnlimitedGroup) {
                return new ResolvedLimit(0L, "UNLIMITED_GROUP");
            }
            long maxGroupLimit = user.getRoles().stream()
                    .map(Role::getDailyTokenLimit)
                    .filter(Objects::nonNull)
                    .filter(v -> v > 0)
                    .mapToLong(Long::longValue)
                    .max()
                    .orElse(0L);
            if (maxGroupLimit > 0) {
                return new ResolvedLimit(maxGroupLimit, "GROUP");
            }
        }
        long global = appSettingService.getGlobalDailyTokenLimit();
        return global > 0 ? new ResolvedLimit(global, "GLOBAL") : new ResolvedLimit(0L, "UNLIMITED");
    }

    private ResolvedLimit resolveMonthlyLimit(User user) {
        if (user.getMonthlyTokenLimit() != null) {
            if (user.getMonthlyTokenLimit() < 0) {
                return new ResolvedLimit(0L, "UNLIMITED_USER");
            }
            if (user.getMonthlyTokenLimit() > 0) {
                return new ResolvedLimit(user.getMonthlyTokenLimit(), "USER");
            }
        }
        if (user.hasRole("ROLE_ADMIN")) {
            return new ResolvedLimit(0L, "ADMIN_UNLIMITED");
        }
        if (user.getRoles() != null && !user.getRoles().isEmpty()) {
            boolean anyUnlimitedGroup = user.getRoles().stream()
                    .map(Role::getMonthlyTokenLimit)
                    .filter(Objects::nonNull)
                    .anyMatch(v -> v < 0);
            if (anyUnlimitedGroup) {
                return new ResolvedLimit(0L, "UNLIMITED_GROUP");
            }
            long maxGroupLimit = user.getRoles().stream()
                    .map(Role::getMonthlyTokenLimit)
                    .filter(Objects::nonNull)
                    .filter(v -> v > 0)
                    .mapToLong(Long::longValue)
                    .max()
                    .orElse(0L);
            if (maxGroupLimit > 0) {
                return new ResolvedLimit(maxGroupLimit, "GROUP");
            }
        }
        long global = appSettingService.getGlobalMonthlyTokenLimit();
        return global > 0 ? new ResolvedLimit(global, "GLOBAL") : new ResolvedLimit(0L, "UNLIMITED");
    }
}
