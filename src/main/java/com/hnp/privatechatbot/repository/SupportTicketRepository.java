package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.*;

/**
 * JDBC persistence layer for user/admin support tickets ({@code support_tickets} and {@code ticket_messages}, Flyway V16).
 */
@Repository
@RequiredArgsConstructor
public class SupportTicketRepository {

    private final JdbcTemplate db;

    public record TicketSummary(
            long id,
            String ticketNumber,
            long userId,
            String username,
            String userFullName,
            Long chatbotId,
            String chatbotName,
            String subject,
            String category,
            String priority,
            String status,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            LocalDateTime closedAt,
            int messageCount) {}

    public record TicketMessageRow(
            long id,
            long ticketId,
            long authorId,
            String authorUsername,
            String authorFullName,
            boolean staffReply,
            String body,
            LocalDateTime createdAt) {}

    private static final String SUMMARY_FROM = """
             FROM support_tickets t
             JOIN users u ON u.id = t.user_id
             LEFT JOIN chatbots b ON b.id = t.chatbot_id""";

    private static final String SUMMARY_SELECT = """
            SELECT t.*, u.username, u.full_name AS user_full_name, b.name AS chatbot_name,
                   (SELECT count(*) FROM ticket_messages m WHERE m.ticket_id = t.id) AS message_count""" + " " + SUMMARY_FROM;

    private static final String SUMMARY_SEARCH = TextSearch.sql(
            "concat(t.ticket_number, ' ', t.subject, ' ', u.username, ' ', coalesce(u.full_name, ''), ' ', coalesce(b.name, ''))");

    private static final RowMapper<TicketSummary> SUMMARY_MAPPER = (rs, i) -> new TicketSummary(
            rs.getLong("id"),
            rs.getString("ticket_number"),
            rs.getLong("user_id"),
            rs.getString("username"),
            rs.getString("user_full_name"),
            rs.getObject("chatbot_id") == null ? null : rs.getLong("chatbot_id"),
            rs.getString("chatbot_name"),
            rs.getString("subject"),
            rs.getString("category"),
            rs.getString("priority"),
            rs.getString("status"),
            rs.getObject("created_at", LocalDateTime.class),
            rs.getObject("updated_at", LocalDateTime.class),
            rs.getObject("closed_at", LocalDateTime.class),
            rs.getInt("message_count"));

    private static final RowMapper<TicketMessageRow> MESSAGE_MAPPER = (rs, i) -> new TicketMessageRow(
            rs.getLong("id"),
            rs.getLong("ticket_id"),
            rs.getLong("author_id"),
            rs.getString("author_username"),
            rs.getString("author_full_name"),
            rs.getBoolean("staff_reply"),
            rs.getString("body"),
            rs.getObject("created_at", LocalDateTime.class));

    public boolean numberExists(String ticketNumber) {
        return db.queryForObject("SELECT count(*) FROM support_tickets WHERE ticket_number = ?", Long.class, ticketNumber) > 0;
    }

    /** Inserts a new ticket and returns its generated ID. */
    public long createTicket(String ticketNumber, long userId, Long chatbotId, String subject,
                             String category, String priority, LocalDateTime now) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO support_tickets
                        (ticket_number, user_id, chatbot_id, subject, category, priority, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)
                    """, new String[]{"id"});
            ps.setString(1, ticketNumber);
            ps.setLong(2, userId);
            if (chatbotId != null) {
                ps.setLong(3, chatbotId);
            } else {
                ps.setNull(3, Types.BIGINT);
            }
            ps.setString(4, subject);
            ps.setString(5, category);
            ps.setString(6, priority);
            ps.setTimestamp(7, Timestamp.valueOf(now));
            ps.setTimestamp(8, Timestamp.valueOf(now));
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            return db.queryForObject("SELECT id FROM support_tickets WHERE ticket_number = ?", Long.class, ticketNumber);
        }
        return key.longValue();
    }

    /** Appends a message to a ticket and refreshes {@code updated_at}. */
    public void addMessage(long ticketId, long authorId, boolean staffReply, String body, LocalDateTime now) {
        db.update("""
                INSERT INTO ticket_messages (ticket_id, author_id, staff_reply, body, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, ticketId, authorId, staffReply, body, now);
        db.update("UPDATE support_tickets SET updated_at = ? WHERE id = ?", now, ticketId);
    }

    /** Updates ticket status and maintains {@code closed_at} and {@code updated_at}. */
    public void updateStatus(long ticketId, String status, LocalDateTime now) {
        LocalDateTime closedAt = "CLOSED".equals(status) ? now : null;
        db.update("UPDATE support_tickets SET status = ?, updated_at = ?, closed_at = ? WHERE id = ?",
                status, now, closedAt, ticketId);
    }

    public Optional<TicketSummary> findById(long ticketId) {
        return db.query(SUMMARY_SELECT + " WHERE t.id = ?", SUMMARY_MAPPER, ticketId).stream().findFirst();
    }

    public List<TicketMessageRow> messages(long ticketId) {
        return db.query("""
                SELECT m.*, u.username AS author_username, u.full_name AS author_full_name
                FROM ticket_messages m
                JOIN users u ON u.id = m.author_id
                WHERE m.ticket_id = ?
                ORDER BY m.created_at ASC, m.id ASC
                """, MESSAGE_MAPPER, ticketId);
    }

    public List<TicketSummary> listForUser(long userId, String status, String q, int limit, long offset) {
        List<Object> values = new ArrayList<>();
        String where = buildUserWhere(userId, status, q, values);
        values.add(limit);
        values.add(offset);
        return db.query(SUMMARY_SELECT + where + " ORDER BY t.updated_at DESC, t.id DESC LIMIT ? OFFSET ?",
                SUMMARY_MAPPER, values.toArray());
    }

    public long countForUser(long userId, String status, String q) {
        List<Object> values = new ArrayList<>();
        String where = buildUserWhere(userId, status, q, values);
        Long count = db.queryForObject("SELECT count(*)" + SUMMARY_FROM + where, Long.class, values.toArray());
        return count == null ? 0L : count;
    }

    /**
     * Lists tickets visible to an admin or chatbot/department manager.
     *
     * @param allowedChatbotIds {@code null} for full admins (sees all tickets including general ones),
     *                          or the scoped chatbot IDs managed by the reviewer.
     */
    public List<TicketSummary> listForAdmin(Collection<Long> allowedChatbotIds, String status, Long chatbotId,
                                            String q, int limit, long offset) {
        if (allowedChatbotIds != null && allowedChatbotIds.isEmpty()) return List.of();
        List<Object> values = new ArrayList<>();
        String where = buildAdminWhere(allowedChatbotIds, status, chatbotId, q, values);
        values.add(limit);
        values.add(offset);
        return db.query(SUMMARY_SELECT + where + " ORDER BY CASE WHEN t.status = 'OPEN' THEN 0 WHEN t.status = 'IN_PROGRESS' THEN 1 WHEN t.status = 'ANSWERED' THEN 2 ELSE 3 END, t.updated_at DESC, t.id DESC LIMIT ? OFFSET ?",
                SUMMARY_MAPPER, values.toArray());
    }

    public long countForAdmin(Collection<Long> allowedChatbotIds, String status, Long chatbotId, String q) {
        if (allowedChatbotIds != null && allowedChatbotIds.isEmpty()) return 0L;
        List<Object> values = new ArrayList<>();
        String where = buildAdminWhere(allowedChatbotIds, status, chatbotId, q, values);
        Long count = db.queryForObject("SELECT count(*)" + SUMMARY_FROM + where, Long.class, values.toArray());
        return count == null ? 0L : count;
    }

    public long countOpen(Collection<Long> allowedChatbotIds) {
        if (allowedChatbotIds != null && allowedChatbotIds.isEmpty()) return 0L;
        List<Object> values = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE t.status IN ('OPEN', 'IN_PROGRESS')");
        if (allowedChatbotIds != null) {
            where.append(" AND t.chatbot_id IN (").append(marks(allowedChatbotIds.size())).append(")");
            values.addAll(allowedChatbotIds);
        }
        Long count = db.queryForObject("SELECT count(*) FROM support_tickets t" + where, Long.class, values.toArray());
        return count == null ? 0L : count;
    }

    private static String buildUserWhere(long userId, String status, String q, List<Object> values) {
        StringBuilder sql = new StringBuilder(" WHERE t.user_id = ?");
        values.add(userId);
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            sql.append(" AND t.status = ?");
            values.add(status.toUpperCase(Locale.ROOT));
        }
        appendSearch(sql, q, values);
        return sql.toString();
    }

    private static String buildAdminWhere(Collection<Long> allowedChatbotIds, String status, Long chatbotId,
                                          String q, List<Object> values) {
        StringBuilder sql = new StringBuilder(" WHERE 1 = 1");
        if (allowedChatbotIds != null) {
            sql.append(" AND t.chatbot_id IN (").append(marks(allowedChatbotIds.size())).append(")");
            values.addAll(allowedChatbotIds);
        }
        if (chatbotId != null) {
            sql.append(" AND t.chatbot_id = ?");
            values.add(chatbotId);
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            sql.append(" AND t.status = ?");
            values.add(status.toUpperCase(Locale.ROOT));
        }
        appendSearch(sql, q, values);
        return sql.toString();
    }

    private static void appendSearch(StringBuilder sql, String q, List<Object> values) {
        for (String pattern : TextSearch.patterns(q)) {
            sql.append(" AND ").append(SUMMARY_SEARCH).append(" LIKE ? ESCAPE '\\'");
            values.add(pattern);
        }
    }

    private static String marks(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }
}
