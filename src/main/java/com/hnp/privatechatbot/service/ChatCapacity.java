package com.hnp.privatechatbot.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Set;

/**
 * Shares one inference budget between REST and SSE on this application instance.
 * The short synchronized sections protect bookkeeping only. No I/O runs under this lock.
 */
@Service
public class ChatCapacity {

    private final int limit;
    /** Keeps one account from using every slot, and bounds how far parallel answers can exceed its token quota. */
    private final int perUser;
    private int inFlight;
    private final java.util.Map<Long, Integer> byUser = new java.util.HashMap<>();
    private final Set<Conversation> active = new HashSet<>();

    /** Scope reservations to the authenticated user even before session ownership is verified. */
    private record Conversation(Long userId, Long sessionId) {}

    /** Configure the ceiling according to provider and embedding capacity. */
    @org.springframework.beans.factory.annotation.Autowired
    public ChatCapacity(@Value("${app.llm.max-concurrent-requests:16}") int limit,
                        @Value("${app.llm.max-concurrent-per-user:4}") int perUser) {
        if (limit < 1 || perUser < 1) {
            throw new IllegalArgumentException("app.llm.max-concurrent-requests and max-concurrent-per-user must be positive");
        }
        this.limit = limit;
        this.perUser = perUser;
    }

    /** One user may use the whole capacity. */
    ChatCapacity(int limit) {
        this(limit, limit);
    }

    /** Reject excess work before creating sessions or persisting prompts. */
    public synchronized Reservation tryAcquire(Long userId, Long sessionId) {
        // Public chatbots share the negative id and have their own limit.
        boolean account = userId != null && userId >= 0;
        if (inFlight >= limit || (account && byUser.getOrDefault(userId, 0) >= perUser)) {
            return null;
        }
        Reservation reservation = new Reservation(userId);
        if (sessionId != null && !reservation.bind(sessionId)) {
            return null;
        }
        inFlight++;
        if (userId != null) byUser.merge(userId, 1, Integer::sum);
        return reservation;
    }

    /** Held until the response, including any partial answer, has been persisted. */
    public final class Reservation implements AutoCloseable {
        private final Long userId;
        private Conversation conversation;
        private boolean closed;

        private Reservation(Long userId) {
            this.userId = userId;
        }

        /** Bind newly created sessions before the SSE metadata exposes their ID. */
        public boolean bind(Long sessionId) {
            synchronized (ChatCapacity.this) {
                if (closed || conversation != null) {
                    throw new IllegalStateException("Reservation already closed or bound");
                }
                Conversation key = new Conversation(userId, sessionId);
                if (!active.add(key)) {
                    return false;
                }
                conversation = key;
                return true;
            }
        }

        /** Release the slot exactly once, including submission and preparation failures. */
        @Override
        public void close() {
            synchronized (ChatCapacity.this) {
                if (!closed) {
                    closed = true;
                    inFlight--;
                    if (userId != null) byUser.computeIfPresent(userId, (id, count) -> count > 1 ? count - 1 : null);
                    if (conversation != null) {
                        active.remove(conversation);
                    }
                }
            }
        }
    }
}
