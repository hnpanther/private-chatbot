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
    private int inFlight;
    private final Set<Conversation> active = new HashSet<>();

    /** Scope reservations to the authenticated user even before session ownership is verified. */
    private record Conversation(Long userId, Long sessionId) {}

    /** Configure the ceiling according to provider and embedding capacity. */
    public ChatCapacity(@Value("${app.llm.max-concurrent-requests:16}") int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("app.llm.max-concurrent-requests must be positive");
        }
        this.limit = limit;
    }

    /** Reject excess work before creating sessions or persisting prompts. */
    public synchronized Reservation tryAcquire(Long userId, Long sessionId) {
        if (inFlight >= limit) {
            return null;
        }
        Reservation reservation = new Reservation(userId);
        if (sessionId != null && !reservation.bind(sessionId)) {
            return null;
        }
        inFlight++;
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
                    if (conversation != null) {
                        active.remove(conversation);
                    }
                }
            }
        }
    }
}
