package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.OtpChallenge;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

/** Persistence operations for durable {@link OtpChallenge} records. */
public interface OtpChallengeRepository extends JpaRepository<OtpChallenge, String> {

    /** Reads a challenge for one check. Parallel guesses wait here, so none of them is missing from the counter. */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM OtpChallenge c WHERE c.id = :id")
    Optional<OtpChallenge> findForCheck(@Param("id") String id);

    /** Cancels all unconsumed active challenges for a user (on resend, new login, or contact change). */
    @Modifying
    @Query("UPDATE OtpChallenge c SET c.cancelled = true WHERE c.user.id = :userId AND c.consumedAt IS NULL AND c.cancelled = false")
    int cancelActiveByUserId(@Param("userId") Long userId);

    /** Cancels one challenge whose code could not be delivered. */
    @Modifying
    @Query("UPDATE OtpChallenge c SET c.cancelled = true WHERE c.id = :id")
    int cancelById(@Param("id") String id);

    /** Returns the most recent challenge issued for the user to enforce resend cooldowns. */
    Optional<OtpChallenge> findTopByUserIdOrderByCreatedAtDesc(Long userId);

    /** Counts challenges issued for a user since {@code since} for per-account rate limiting. */
    long countByUserIdAndCreatedAtAfter(Long userId, LocalDateTime since);

    /** Purges expired or completed challenges older than {@code cutoff}. */
    @Modifying
    @Query("DELETE FROM OtpChallenge c WHERE c.expiresAt < :cutoff")
    int deleteExpiredBefore(@Param("cutoff") LocalDateTime cutoff);
}
