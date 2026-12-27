package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Links between chatbots, departments, managers, members, document categories and access requests (Flyway V13).
 * They are plain link tables, so saving a chatbot or document from a form can never clear them by accident.
 */
@Repository
@RequiredArgsConstructor
public class ChatbotAccessRepository {

    private final JdbcTemplate db;

    /** Category that groups documents. A document can have several. */
    public record Category(long id, String name, int documents, int members) {}

    /** One person with own access to a chatbot. */
    public record Member(long id, long chatbotId, String chatbot, long userId, String username, String fullName,
                         String mobile, boolean enabled, boolean allDocuments, String grantedBy, LocalDateTime createdAt) {}

    /** {@code accountName} is the existing account with this mobile number or user id, so the reviewer sees a mismatch. */
    public record Request(long id, long chatbotId, String chatbot, Long userId, String fullName, String mobile, String note,
                          String status, LocalDateTime createdAt, String reviewedBy, LocalDateTime reviewedAt,
                          String reviewNote, String accountName) {}

    private static final RowMapper<Member> MEMBER = (rs, i) -> new Member(rs.getLong("id"), rs.getLong("chatbot_id"),
            rs.getString("chatbot"), rs.getLong("user_id"), rs.getString("username"), rs.getString("full_name"),
            rs.getString("mobile"), rs.getBoolean("enabled"), rs.getBoolean("all_documents"), rs.getString("granted_by"),
            rs.getObject("created_at", LocalDateTime.class));

    private static final RowMapper<Request> REQUEST = (rs, i) -> new Request(rs.getLong("id"), rs.getLong("chatbot_id"),
            rs.getString("chatbot"), rs.getObject("user_id", Long.class), rs.getString("full_name"), rs.getString("mobile"),
            rs.getString("note"), rs.getString("status"), rs.getObject("created_at", LocalDateTime.class),
            rs.getString("reviewed_by"), rs.getObject("reviewed_at", LocalDateTime.class), rs.getString("review_note"),
            rs.getString("account_name"));

    // ── Departments and managers ──────────────────────────────────────────────

    /** Chatbots that name one of these departments as a further department. */
    public Set<Long> chatbotsOfDepartments(Collection<Long> departmentIds) {
        return ids("SELECT DISTINCT chatbot_id FROM chatbot_departments WHERE department_id IN ", departmentIds);
    }

    public Set<Long> managedChatbots(long userId) {
        return new LinkedHashSet<>(db.queryForList("SELECT chatbot_id FROM chatbot_managers WHERE user_id = ?", Long.class, userId));
    }

    public Map<Long, List<Long>> departmentsByChatbot() {
        return grouped("SELECT chatbot_id, department_id FROM chatbot_departments ORDER BY 1, 2");
    }

    /** Usernames for the chatbot form. */
    public Map<Long, List<String>> managersByChatbot() {
        Map<Long, List<String>> result = new LinkedHashMap<>();
        db.query("SELECT m.chatbot_id, u.username FROM chatbot_managers m JOIN users u ON u.id = m.user_id ORDER BY 1, 2", rs -> {
            result.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>()).add(rs.getString(2));
        });
        return result;
    }

    public void replaceDepartments(long chatbotId, Collection<Long> departmentIds) {
        replace("chatbot_departments", "chatbot_id", "department_id", chatbotId, departmentIds);
    }

    public void replaceManagers(long chatbotId, Collection<Long> userIds) {
        replace("chatbot_managers", "chatbot_id", "user_id", chatbotId, userIds);
    }

    // ── Members ───────────────────────────────────────────────────────────────

    public Set<Long> memberChatbots(long userId) {
        return new LinkedHashSet<>(db.queryForList("SELECT chatbot_id FROM chatbot_members WHERE user_id = ?", Long.class, userId));
    }

    /**
     * Documents that a limited member may read, or null when nothing limits this person. The caller still applies the
     * scope, enabled and validity rules.
     */
    public Set<Long> allowedDocuments(long chatbotId, long userId) {
        List<Long> limited = db.queryForList("SELECT id FROM chatbot_members WHERE chatbot_id = ? AND user_id = ? AND NOT all_documents",
                Long.class, chatbotId, userId);
        return limited.isEmpty() ? null : new HashSet<>(db.queryForList("""
                SELECT DISTINCT l.document_id FROM document_category_links l
                JOIN chatbot_member_categories c ON c.category_id = l.category_id WHERE c.member_id = ?
                """, Long.class, limited.getFirst()));
    }

    /** Creates or updates the access of one person, so approving twice cannot create two rows. */
    public void saveMember(long chatbotId, long userId, boolean allDocuments, Collection<Long> categoryIds, String actor) {
        if (db.update("UPDATE chatbot_members SET all_documents = ?, granted_by = ? WHERE chatbot_id = ? AND user_id = ?",
                allDocuments, actor, chatbotId, userId) == 0) {
            db.update("INSERT INTO chatbot_members (chatbot_id, user_id, all_documents, granted_by, created_at) VALUES (?,?,?,?,?)",
                    chatbotId, userId, allDocuments, actor, LocalDateTime.now());
        }
        long id = db.queryForObject("SELECT id FROM chatbot_members WHERE chatbot_id = ? AND user_id = ?", Long.class, chatbotId, userId);
        replace("chatbot_member_categories", "member_id", "category_id", id, allDocuments ? List.of() : categoryIds);
    }

    public Optional<Member> member(long id) {
        return db.query(MEMBER_SQL + " WHERE m.id = ?", MEMBER, id).stream().findFirst();
    }

    public void deleteMember(long id) {
        db.update("DELETE FROM chatbot_members WHERE id = ?", id);
    }

    private static final String MEMBER_FROM = " FROM chatbot_members m JOIN chatbots b ON b.id = m.chatbot_id JOIN users u ON u.id = m.user_id";
    private static final String MEMBER_SQL = "SELECT m.*, b.name AS chatbot, u.username, u.full_name, u.mobile, u.enabled" + MEMBER_FROM;

    /** {@code chatbots} is the scope of the reviewer. */
    public List<Member> members(Collection<Long> chatbots, String search, int limit, long offset) {
        return page(MEMBER_SQL, MEMBER_TEXT, chatbots, null, search, " ORDER BY b.name, u.full_name, m.id", limit, offset, MEMBER);
    }

    public long countMembers(Collection<Long> chatbots, String search) {
        return count(MEMBER_FROM, MEMBER_TEXT, chatbots, null, search);
    }

    private static final String MEMBER_TEXT = TextSearch.sql("concat(u.full_name, ' ', u.username, ' ', coalesce(u.mobile, ''), ' ', b.name)");

    public Map<Long, List<Long>> categoriesByMember(Collection<Long> memberIds) {
        return grouped("SELECT member_id, category_id FROM chatbot_member_categories WHERE member_id IN ", memberIds);
    }

    // ── Categories ────────────────────────────────────────────────────────────

    public List<Category> categories() {
        return db.query("""
                SELECT c.id, c.name, (SELECT count(*) FROM document_category_links l WHERE l.category_id = c.id) AS documents,
                    (SELECT count(*) FROM chatbot_member_categories m WHERE m.category_id = c.id) AS members
                FROM document_categories c ORDER BY c.name
                """, (rs, i) -> new Category(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4)));
    }

    public Map<Long, List<Long>> categoriesByDocument(Collection<Long> documentIds) {
        return grouped("SELECT document_id, category_id FROM document_category_links WHERE document_id IN ", documentIds);
    }

    public void replaceDocumentCategories(long documentId, Collection<Long> categoryIds) {
        replace("document_category_links", "document_id", "category_id", documentId, categoryIds);
    }

    public boolean categoryNameTaken(String name, Long except) {
        return db.queryForObject("SELECT count(*) FROM document_categories WHERE normalized_name = ? AND id <> ?", Long.class,
                TextSearch.compact(name), except == null ? -1L : except) > 0;
    }

    public void createCategory(String name) {
        db.update("INSERT INTO document_categories (name, normalized_name) VALUES (?,?)", name, TextSearch.compact(name));
    }

    public boolean renameCategory(long id, String name) {
        return db.update("UPDATE document_categories SET name = ?, normalized_name = ? WHERE id = ?", name, TextSearch.compact(name), id) > 0;
    }

    public void deleteCategory(long id) {
        db.update("DELETE FROM document_categories WHERE id = ?", id);
    }

    // ── Requests ──────────────────────────────────────────────────────────────

    /** Stores a request unless the same person already waits for the same chatbot. */
    public boolean createRequest(long chatbotId, Long userId, String fullName, String mobile, String note) {
        Long waiting = db.queryForObject("""
                SELECT count(*) FROM access_requests WHERE status = 'PENDING' AND chatbot_id = ? AND (user_id = ? OR mobile = ?)
                """, Long.class, chatbotId, userId == null ? -1L : userId, mobile == null ? "" : mobile);
        return waiting == 0 && db.update("""
                INSERT INTO access_requests (chatbot_id, user_id, full_name, mobile, note, created_at) VALUES (?,?,?,?,?,?)
                """, chatbotId, userId, fullName, mobile, note, LocalDateTime.now()) > 0;
    }

    public long countPending() {
        return db.queryForObject("SELECT count(*) FROM access_requests WHERE status = 'PENDING'", Long.class);
    }

    /** Locks the row, so two reviewers cannot decide the same request. */
    public Optional<Request> lockRequest(long id) {
        db.queryForList("SELECT id FROM access_requests WHERE id = ? FOR UPDATE", Long.class, id);
        return db.query(REQUEST_SQL + " WHERE r.id = ?", REQUEST, id).stream().findFirst();
    }

    public void decide(long id, String status, Long userId, String reviewer, String note) {
        db.update("UPDATE access_requests SET status = ?, user_id = ?, reviewed_by = ?, reviewed_at = ?, review_note = ? WHERE id = ?",
                status, userId, reviewer, LocalDateTime.now(), note, id);
    }

    public List<Request> requestsOf(long userId) {
        return db.query(REQUEST_SQL + " WHERE r.user_id = ? ORDER BY r.created_at DESC LIMIT 50", REQUEST, userId);
    }

    private static final String REQUEST_FROM = """
             FROM access_requests r JOIN chatbots b ON b.id = r.chatbot_id
            LEFT JOIN users u ON u.id = r.user_id OR (r.user_id IS NULL AND u.mobile = r.mobile)""";
    private static final String REQUEST_SQL = "SELECT r.*, b.name AS chatbot, CASE WHEN u.id IS NULL THEN NULL ELSE concat(u.full_name, ' (', u.username, ')') END AS account_name" + REQUEST_FROM;
    private static final String REQUEST_TEXT = TextSearch.sql("concat(r.full_name, ' ', coalesce(r.mobile, ''), ' ', b.name)");

    public List<Request> requests(Collection<Long> chatbots, String status, String search, int limit, long offset) {
        return page(REQUEST_SQL, REQUEST_TEXT, chatbots, status, search,
                "PENDING".equals(status) ? " ORDER BY r.created_at, r.id" : " ORDER BY r.created_at DESC, r.id DESC", limit, offset, REQUEST);
    }

    public long countRequests(Collection<Long> chatbots, String status, String search) {
        return count(REQUEST_FROM, REQUEST_TEXT, chatbots, status, search);
    }

    // ── Shared SQL ────────────────────────────────────────────────────────────

    private <T> List<T> page(String select, String text, Collection<Long> chatbots, String status, String search,
                             String order, int limit, long offset, RowMapper<T> mapper) {
        if (chatbots.isEmpty()) return List.of();
        List<Object> values = new ArrayList<>();
        String where = where(text, chatbots, status, search, values);
        values.add(limit);
        values.add(offset);
        return db.query(select + where + order + " LIMIT ? OFFSET ?", mapper, values.toArray());
    }

    private long count(String from, String text, Collection<Long> chatbots, String status, String search) {
        if (chatbots.isEmpty()) return 0;
        List<Object> values = new ArrayList<>();
        String where = where(text, chatbots, status, search, values);
        return db.queryForObject("SELECT count(*)" + from + where, Long.class, values.toArray());
    }

    private static String where(String text, Collection<Long> chatbots, String status, String search, List<Object> values) {
        values.addAll(chatbots);
        String sql = " WHERE b.id IN (" + marks(chatbots.size()) + ")";
        if (status != null) {
            sql += " AND r.status = ?";
            values.add(status);
        }
        for (String pattern : TextSearch.patterns(search)) {
            sql += " AND " + text + " LIKE ? ESCAPE '\\'";
            values.add(pattern);
        }
        return sql;
    }

    private Set<Long> ids(String sql, Collection<Long> values) {
        return values.isEmpty() ? Set.of()
                : new LinkedHashSet<>(db.queryForList(sql + "(" + marks(values.size()) + ")", Long.class, values.toArray()));
    }

    private Map<Long, List<Long>> grouped(String sql, Collection<Long> values) {
        return values.isEmpty() ? Map.of() : grouped(sql + "(" + marks(values.size()) + ") ORDER BY 1, 2", values.toArray());
    }

    private Map<Long, List<Long>> grouped(String sql, Object... values) {
        Map<Long, List<Long>> result = new LinkedHashMap<>();
        db.query(sql, rs -> {
            result.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>()).add(rs.getLong(2));
        }, values);
        return result;
    }

    /** Table and column names are constants of this class. */
    private void replace(String table, String owner, String column, long ownerId, Collection<Long> values) {
        db.update("DELETE FROM " + table + " WHERE " + owner + " = ?", ownerId);
        db.batchUpdate("INSERT INTO " + table + " (" + owner + ", " + column + ") VALUES (?, ?)",
                new LinkedHashSet<>(values).stream().map(value -> new Object[]{ownerId, value}).toList());
    }

    private static String marks(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }
}
