package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.dto.DocumentLimit;
import com.hnp.privatechatbot.util.TextSearch;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Links between chatbots, departments, managers, members, document categories and access requests (Flyway V13, V15).
 * They are plain link tables, so saving a chatbot or document from a form can never clear them by accident.
 */
@Repository
@RequiredArgsConstructor
public class ChatbotAccessRepository {

    private final JdbcTemplate db;

    /** Category that groups documents. A document can have several. */
    public record Category(long id, String name, int documents, int members) {}

    /** Document in the access dialog (with global flag and category IDs for rich chatbot-scoped selection). */
    public record DocumentItem(long id, String name, boolean globalScope, List<Long> categoryIds) {
        public DocumentItem(long id, String name) {
            this(id, name, false, List.of());
        }
    }

    /** Category available within a specific chatbot with its document count in that chatbot. */
    public record ScopedCategory(long id, String name, int docCount) {}

    /** Department granted access to a chatbot with optional category/document limits (default all_documents = true). */
    public record DepartmentAccess(long chatbotId, String chatbot, long departmentId, String departmentName,
                                   boolean allDocuments, String grantedBy, LocalDateTime createdAt) {
        /** Stable composite key used to look up category and document maps in Thymeleaf templates. */
        public String key() {
            return chatbotId + ":" + departmentId;
        }
    }

    /** Account in the access dialog. {@code member} tells that saving replaces an existing limit. */
    public record Person(String username, String fullName, boolean member) {}

    /** Enabled account selectable as a chatbot manager in the searchable chatbot settings picker. */
    public record ManagerCandidate(String username, String fullName, String mobile, String departments) {}

    /** One person with own access (or explicit disable override) to a chatbot. */
    public record Member(long id, long chatbotId, String chatbot, long userId, String username, String fullName,
                         String mobile, boolean enabled, boolean accessEnabled, boolean allDocuments, String grantedBy,
                         LocalDateTime createdAt) {}

    /** Document limit assigned to an entire role group for a specific chatbot. */
    public record RoleLimit(long id, long chatbotId, String chatbot, long roleId, String roleName, String roleLabel,
                            boolean allDocuments, String grantedBy, LocalDateTime createdAt) {}

    /** {@code accountName} is the existing account with this mobile number or user id, so the reviewer sees a mismatch. */
    public record Request(long id, long chatbotId, String chatbot, Long userId, String fullName, String email, String mobile,
                          String note, String status, LocalDateTime createdAt, String reviewedBy, LocalDateTime reviewedAt,
                          String reviewNote, String accountName) {}

    private static final RowMapper<Member> MEMBER = (rs, i) -> new Member(rs.getLong("id"), rs.getLong("chatbot_id"),
            rs.getString("chatbot"), rs.getLong("user_id"), rs.getString("username"), rs.getString("full_name"),
            rs.getString("mobile"), rs.getBoolean("enabled"), rs.getBoolean("access_enabled"), rs.getBoolean("all_documents"),
            rs.getString("granted_by"), rs.getObject("created_at", LocalDateTime.class));

    private static final RowMapper<RoleLimit> ROLE_LIMIT = (rs, i) -> new RoleLimit(rs.getLong("id"), rs.getLong("chatbot_id"),
            rs.getString("chatbot"), rs.getLong("role_id"), rs.getString("role_name"),
            rs.getString("role_label") != null && !rs.getString("role_label").isBlank()
                    ? rs.getString("role_label") : rs.getString("role_name"),
            rs.getBoolean("all_documents"), rs.getString("granted_by"), rs.getObject("created_at", LocalDateTime.class));

    private static final RowMapper<Request> REQUEST = (rs, i) -> new Request(rs.getLong("id"), rs.getLong("chatbot_id"),
            rs.getString("chatbot"), rs.getObject("user_id", Long.class), rs.getString("full_name"),
            rs.getString("email"), rs.getString("mobile"),
            rs.getString("note"), rs.getString("status"), rs.getObject("created_at", LocalDateTime.class),
            rs.getString("reviewed_by"), rs.getObject("reviewed_at", LocalDateTime.class), rs.getString("review_note"),
            rs.getString("account_name"));

    private static final RowMapper<DepartmentAccess> DEPT_ACCESS = (rs, i) -> new DepartmentAccess(
            rs.getLong("chatbot_id"), rs.getString("chatbot"), rs.getLong("department_id"),
            rs.getString("department_name"), rs.getBoolean("all_documents"),
            rs.getString("granted_by"), rs.getObject("created_at", LocalDateTime.class));

    // ── Departments and managers ──────────────────────────────────────────────

    /** Chatbots that name one of these departments as a further department. */
    public Set<Long> chatbotsOfDepartments(Collection<Long> departmentIds) {
        return ids("SELECT DISTINCT chatbot_id FROM chatbot_departments WHERE department_id IN ", departmentIds);
    }

    /** Chatbots granted to any of {@code roleIds} via {@code chatbot_role_limits (grants_access = TRUE)}. */
    public Set<Long> chatbotsOfRoles(Collection<Long> roleIds) {
        return ids("SELECT DISTINCT chatbot_id FROM chatbot_role_limits WHERE grants_access = TRUE AND role_id IN ", roleIds);
    }

    /** True when {@code roleId} carries chatbot-level or restricted-document data grants (A06). */
    public boolean roleHasDataGrants(long roleId) {
        Long limits = db.queryForObject("SELECT count(*) FROM chatbot_role_limits WHERE role_id = ?", Long.class, roleId);
        if (limits != null && limits > 0) return true;
        Long docs = db.queryForObject("SELECT count(*) FROM document_allowed_roles WHERE role_id = ?", Long.class, roleId);
        return docs != null && docs > 0;
    }

    /** True when {@code userId} holds direct chatbot memberships or confidential document grants (A06). */
    public boolean userHasDirectDataGrants(long userId) {
        Long members = db.queryForObject("SELECT count(*) FROM chatbot_members WHERE user_id = ?", Long.class, userId);
        if (members != null && members > 0) return true;
        Long docs = db.queryForObject("SELECT count(*) FROM document_allowed_users WHERE user_id = ?", Long.class, userId);
        return docs != null && docs > 0;
    }

    public Set<Long> managedChatbots(long userId) {
        return new LinkedHashSet<>(db.queryForList("SELECT chatbot_id FROM chatbot_managers WHERE user_id = ?", Long.class, userId));
    }

    public Map<Long, List<Long>> departmentsByChatbot() {
        return grouped("SELECT chatbot_id, department_id FROM chatbot_departments ORDER BY 1, 2");
    }

    /** Lightweight existence check avoiding a full-table scan of {@code chatbot_departments} during RAG retrieval. */
    public boolean hasDepartmentRow(long chatbotId, long departmentId) {
        Long count = db.queryForObject(
                "SELECT count(*) FROM chatbot_departments WHERE chatbot_id = ? AND department_id = ?",
                Long.class, chatbotId, departmentId);
        return count != null && count > 0;
    }

    /** Usernames for the chatbot form. */
    public Map<Long, List<String>> managersByChatbot() {
        Map<Long, List<String>> result = new LinkedHashMap<>();
        db.query("SELECT m.chatbot_id, u.username FROM chatbot_managers m JOIN users u ON u.id = m.user_id ORDER BY 1, 2", rs -> {
            result.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>()).add(rs.getString(2));
        });
        return result;
    }

    /** Manager summaries (username + full name + mobile) keyed by chatbot ID for the searchable manager picker. */
    public Map<Long, List<ManagerCandidate>> managerSummariesByChatbot() {
        Map<Long, List<ManagerCandidate>> result = new LinkedHashMap<>();
        db.query("SELECT m.chatbot_id, u.username, u.full_name, u.mobile"
                + " FROM chatbot_managers m JOIN users u ON u.id = m.user_id ORDER BY 1, u.full_name, u.username", rs -> {
            result.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>())
                    .add(new ManagerCandidate(rs.getString(2), rs.getString(3), rs.getString(4), ""));
        });
        return result;
    }

    /**
     * Synchronizes further departments from the chatbot form while preserving existing
     * {@code all_documents} and category/document limits on departments that remain linked.
     */
    public void replaceDepartments(long chatbotId, Collection<Long> departmentIds) {
        Set<Long> wanted = new LinkedHashSet<>(departmentIds);
        if (wanted.isEmpty()) {
            db.update("DELETE FROM chatbot_departments WHERE chatbot_id = ?", chatbotId);
            return;
        }
        List<Object> delParams = new ArrayList<>();
        delParams.add(chatbotId);
        delParams.addAll(wanted);
        db.update("DELETE FROM chatbot_departments WHERE chatbot_id = ? AND department_id NOT IN (" + marks(wanted.size()) + ")",
                delParams.toArray());
        Set<Long> existing = new HashSet<>(db.queryForList(
                "SELECT department_id FROM chatbot_departments WHERE chatbot_id = ?", Long.class, chatbotId));
        LocalDateTime now = LocalDateTime.now();
        for (Long deptId : wanted) {
            if (!existing.contains(deptId)) {
                db.update("INSERT INTO chatbot_departments (chatbot_id, department_id, all_documents, created_at) VALUES (?, ?, TRUE, ?)",
                        chatbotId, deptId, now);
            }
        }
    }

    private static final String DEPT_ACCESS_FROM = " FROM chatbot_departments cd JOIN chatbots b ON b.id = cd.chatbot_id JOIN departments d ON d.id = cd.department_id";
    private static final String DEPT_ACCESS_SQL = "SELECT cd.*, b.name AS chatbot, d.name AS department_name" + DEPT_ACCESS_FROM;
    private static final String DEPT_ACCESS_TEXT = TextSearch.sql("concat(d.name, ' ', coalesce(d.name_en, ''), ' ', b.name)");

    public List<DepartmentAccess> departmentAccess(Collection<Long> chatbots, String search, int limit, long offset) {
        return page(DEPT_ACCESS_SQL, DEPT_ACCESS_TEXT, chatbots, null, search, " ORDER BY b.name, d.name", limit, offset, DEPT_ACCESS);
    }

    public long countDepartmentAccess(Collection<Long> chatbots, String search) {
        return count(DEPT_ACCESS_FROM, DEPT_ACCESS_TEXT, chatbots, null, search);
    }

    public void saveDepartmentAccess(long chatbotId, long departmentId, DocumentLimit limit, String actor) {
        if (db.update("UPDATE chatbot_departments SET all_documents = ?, granted_by = ? WHERE chatbot_id = ? AND department_id = ?",
                limit.allDocuments(), actor, chatbotId, departmentId) == 0) {
            db.update("INSERT INTO chatbot_departments (chatbot_id, department_id, all_documents, granted_by, created_at) VALUES (?, ?, ?, ?, ?)",
                    chatbotId, departmentId, limit.allDocuments(), actor, LocalDateTime.now());
        }
        db.update("DELETE FROM chatbot_department_categories WHERE chatbot_id = ? AND department_id = ?", chatbotId, departmentId);
        if (!limit.allDocuments() && !limit.categoryIds().isEmpty()) {
            db.batchUpdate("INSERT INTO chatbot_department_categories (chatbot_id, department_id, category_id) VALUES (?, ?, ?)",
                    new LinkedHashSet<>(limit.categoryIds()).stream().map(c -> new Object[]{chatbotId, departmentId, c}).toList());
        }
        db.update("DELETE FROM chatbot_department_documents WHERE chatbot_id = ? AND department_id = ?", chatbotId, departmentId);
        if (!limit.allDocuments() && !limit.documentIds().isEmpty()) {
            db.batchUpdate("INSERT INTO chatbot_department_documents (chatbot_id, department_id, document_id) VALUES (?, ?, ?)",
                    new LinkedHashSet<>(limit.documentIds()).stream().map(d -> new Object[]{chatbotId, departmentId, d}).toList());
        }
    }

    public void deleteDepartmentAccess(long chatbotId, long departmentId) {
        db.update("DELETE FROM chatbot_departments WHERE chatbot_id = ? AND department_id = ?", chatbotId, departmentId);
    }

    /** Batched category lookup for department access rows (avoids N+1 queries on /admin/access?view=departments). */
    public Map<String, List<Long>> categoriesByDepartmentAccess(Collection<DepartmentAccess> rows) {
        Map<String, List<Long>> result = new LinkedHashMap<>();
        if (rows == null || rows.isEmpty()) return result;
        Set<Long> botIds = rows.stream().map(DepartmentAccess::chatbotId).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> wantedKeys = rows.stream().map(DepartmentAccess::key).collect(java.util.stream.Collectors.toSet());
        db.query("SELECT chatbot_id, department_id, category_id FROM chatbot_department_categories"
                        + " WHERE chatbot_id IN (" + marks(botIds.size()) + ") ORDER BY 1, 2, 3",
                rs -> {
                    String key = rs.getLong(1) + ":" + rs.getLong(2);
                    if (wantedKeys.contains(key)) {
                        result.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getLong(3));
                    }
                }, botIds.toArray());
        return result;
    }

    /** Batched document lookup for department access rows (avoids N+1 queries on /admin/access?view=departments). */
    public Map<String, List<DocumentItem>> documentsByDepartmentAccess(Collection<DepartmentAccess> rows) {
        Map<String, List<DocumentItem>> result = new LinkedHashMap<>();
        if (rows == null || rows.isEmpty()) return result;
        Set<Long> botIds = rows.stream().map(DepartmentAccess::chatbotId).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> wantedKeys = rows.stream().map(DepartmentAccess::key).collect(java.util.stream.Collectors.toSet());
        db.query("SELECT l.chatbot_id, l.department_id, d.id, d.original_filename, d.global_scope"
                        + " FROM chatbot_department_documents l"
                        + " JOIN knowledge_documents d ON d.id = l.document_id"
                        + " WHERE l.chatbot_id IN (" + marks(botIds.size()) + ") AND " + IN_CHATBOT.formatted("l.chatbot_id")
                        + " ORDER BY l.chatbot_id, l.department_id, d.original_filename, d.id",
                rs -> {
                    String key = rs.getLong(1) + ":" + rs.getLong(2);
                    if (wantedKeys.contains(key)) {
                        result.computeIfAbsent(key, k -> new ArrayList<>())
                                .add(new DocumentItem(rs.getLong(3), rs.getString(4), rs.getBoolean(5), List.of()));
                    }
                }, botIds.toArray());
        return result;
    }

    /**
     * Resolves document IDs permitted by department-level limits on {@code chatbotId} for {@code departmentIds}.
     * Returns {@code null} when no limiting department row exists or any matched department row has {@code all_documents = TRUE}.
     */
    public Set<Long> allowedDocumentsForDepartments(long chatbotId, Collection<Long> departmentIds) {
        if (departmentIds == null || departmentIds.isEmpty()) return null;
        List<Object> params = new ArrayList<>();
        params.add(chatbotId);
        params.addAll(departmentIds);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT department_id, all_documents FROM chatbot_departments WHERE chatbot_id = ? AND department_id IN (" + marks(departmentIds.size()) + ")",
                params.toArray());
        if (rows.isEmpty()) return null;
        List<Long> limitedDeptIds = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (Boolean.TRUE.equals(row.get("all_documents"))) {
                return null;
            }
            limitedDeptIds.add(((Number) row.get("department_id")).longValue());
        }
        if (limitedDeptIds.isEmpty()) return null;
        List<Object> unionParams = new ArrayList<>();
        unionParams.add(chatbotId);
        unionParams.addAll(limitedDeptIds);
        unionParams.add(chatbotId);
        unionParams.addAll(limitedDeptIds);
        String inMarks = marks(limitedDeptIds.size());
        return new HashSet<>(db.queryForList(
                "SELECT l.document_id FROM document_category_links l"
                        + " JOIN chatbot_department_categories c ON c.category_id = l.category_id"
                        + " JOIN knowledge_documents d ON d.id = l.document_id"
                        + " WHERE d.enabled = TRUE AND c.chatbot_id = ? AND c.department_id IN (" + inMarks + ")"
                        + " UNION SELECT dd.document_id FROM chatbot_department_documents dd"
                        + " JOIN knowledge_documents d ON d.id = dd.document_id"
                        + " WHERE d.enabled = TRUE AND dd.chatbot_id = ? AND dd.department_id IN (" + inMarks + ")",
                Long.class, unionParams.toArray()));
    }

    public void replaceManagers(long chatbotId, Collection<Long> userIds) {
        replace("chatbot_managers", "chatbot_id", "user_id", chatbotId, userIds);
    }

    // ── Members ───────────────────────────────────────────────────────────────

    public Set<Long> memberChatbots(long userId) {
        return new LinkedHashSet<>(db.queryForList(
                "SELECT chatbot_id FROM chatbot_members WHERE user_id = ? AND access_enabled = TRUE", Long.class, userId));
    }

    /** Chatbots where this user has been explicitly disabled by a department/chatbot manager or admin. */
    public Set<Long> disabledMemberChatbots(long userId) {
        return new LinkedHashSet<>(db.queryForList(
                "SELECT chatbot_id FROM chatbot_members WHERE user_id = ? AND access_enabled = FALSE", Long.class, userId));
    }

    /**
     * Documents that a limited member may read, or null when nothing limits this person directly.
     * The caller still applies role-group limits, document-level audience restrictions, scope, enabled, and validity rules.
     */
    public Set<Long> allowedDocuments(long chatbotId, long userId) {
        List<Long> limited = db.queryForList(
                "SELECT id FROM chatbot_members WHERE chatbot_id = ? AND user_id = ? AND access_enabled = TRUE AND NOT all_documents",
                Long.class, chatbotId, userId);
        return limited.isEmpty() ? null : new HashSet<>(db.queryForList("""
                SELECT l.document_id FROM document_category_links l
                JOIN chatbot_member_categories c ON c.category_id = l.category_id
                JOIN knowledge_documents d ON d.id = l.document_id
                WHERE d.enabled = TRUE AND c.member_id = ?
                UNION SELECT md.document_id FROM chatbot_member_documents md
                JOIN knowledge_documents d ON d.id = md.document_id
                WHERE d.enabled = TRUE AND md.member_id = ?
                """, Long.class, limited.getFirst(), limited.getFirst()));
    }

    /** Returns true when this user has an explicit unrestricted ({@code all_documents = TRUE}) member row on this bot. */
    public boolean hasExplicitUnrestrictedMember(long chatbotId, long userId) {
        Long count = db.queryForObject(
                "SELECT count(*) FROM chatbot_members WHERE chatbot_id = ? AND user_id = ? AND access_enabled = TRUE AND all_documents = TRUE",
                Long.class, chatbotId, userId);
        return count != null && count > 0;
    }

    /** True when one of these groups was given all documents of this chatbot on the access page. */
    public boolean hasUnrestrictedRole(long chatbotId, Collection<Long> roleIds) {
        if (roleIds.isEmpty()) return false;
        List<Object> params = new ArrayList<>(roleIds);
        params.add(chatbotId);
        return db.queryForObject("SELECT count(*) FROM chatbot_role_limits WHERE all_documents = TRUE AND role_id IN ("
                + marks(roleIds.size()) + ") AND chatbot_id = ?", Long.class, params.toArray()) > 0;
    }

    /** Creates or updates the access of one person, so approving twice cannot create two rows. */
    public void saveMember(long chatbotId, long userId, DocumentLimit limit, String actor) {
        saveMember(chatbotId, userId, limit, true, actor);
    }

    /** Creates or updates a member row with explicit {@code accessEnabled} state. */
    public void saveMember(long chatbotId, long userId, DocumentLimit limit, boolean accessEnabled, String actor) {
        if (db.update("UPDATE chatbot_members SET all_documents = ?, access_enabled = ?, granted_by = ? WHERE chatbot_id = ? AND user_id = ?",
                limit.allDocuments(), accessEnabled, actor, chatbotId, userId) == 0) {
            db.update("INSERT INTO chatbot_members (chatbot_id, user_id, access_enabled, all_documents, granted_by, created_at) VALUES (?,?,?,?,?,?)",
                    chatbotId, userId, accessEnabled, limit.allDocuments(), actor, LocalDateTime.now());
        }
        long id = db.queryForObject("SELECT id FROM chatbot_members WHERE chatbot_id = ? AND user_id = ?", Long.class, chatbotId, userId);
        replace("chatbot_member_categories", "member_id", "category_id", id, limit.categoryIds());
        replace("chatbot_member_documents", "member_id", "document_id", id, limit.documentIds());
    }

    /** Blocks a person. The categories and documents of an existing row stay, so a later release restores the same limit. */
    public void blockMember(long chatbotId, long userId, String actor) {
        if (db.update("UPDATE chatbot_members SET access_enabled = FALSE, granted_by = ? WHERE chatbot_id = ? AND user_id = ?",
                actor, chatbotId, userId) == 0) {
            saveMember(chatbotId, userId, DocumentLimit.all(), false, actor);
        }
    }

    /** Updates ONLY document limits for an existing member without touching {@code access_enabled} (A25). */
    public void updateMemberLimitOnly(long memberId, DocumentLimit limit, String actor) {
        int updated = db.update(
                "UPDATE chatbot_members SET all_documents = ?, granted_by = ?, version = version + 1 WHERE id = ?",
                limit.allDocuments(), actor, memberId);
        if (updated == 0) {
            throw new IllegalArgumentException("این دسترسی دیگر وجود ندارد.");
        }
        replace("chatbot_member_categories", "member_id", "category_id", memberId, limit.categoryIds());
        replace("chatbot_member_documents", "member_id", "document_id", memberId, limit.documentIds());
    }

    /** Atomically flips {@code access_enabled} in SQL so concurrent toggles cannot race on a stale read (A25). */
    public boolean toggleMemberAccess(long memberId, String actor) {
        int updated = db.update(
                "UPDATE chatbot_members SET access_enabled = NOT access_enabled, version = version + 1, granted_by = ? WHERE id = ?",
                actor, memberId);
        if (updated == 0) {
            throw new IllegalArgumentException("این دسترسی دیگر وجود ندارد.");
        }
        Boolean current = db.queryForObject("SELECT access_enabled FROM chatbot_members WHERE id = ?", Boolean.class, memberId);
        return Boolean.TRUE.equals(current);
    }

    // ── Role-Group Document Limits (V16) ──────────────────────────────────────

    private static final String ROLE_LIMIT_FROM = " FROM chatbot_role_limits l JOIN chatbots b ON b.id = l.chatbot_id JOIN roles r ON r.id = l.role_id";
    private static final String ROLE_LIMIT_SQL = "SELECT l.*, b.name AS chatbot, r.name AS role_name, r.display_name AS role_label" + ROLE_LIMIT_FROM;
    private static final String ROLE_LIMIT_TEXT = TextSearch.sql("concat(coalesce(r.display_name, ''), ' ', r.name, ' ', b.name)");

    public List<RoleLimit> roleLimits(Collection<Long> chatbots, String search, int limit, long offset) {
        return page(ROLE_LIMIT_SQL, ROLE_LIMIT_TEXT, chatbots, null, search, " ORDER BY b.name, r.name, l.id", limit, offset, ROLE_LIMIT);
    }

    public long countRoleLimits(Collection<Long> chatbots, String search) {
        return count(ROLE_LIMIT_FROM, ROLE_LIMIT_TEXT, chatbots, null, search);
    }

    public Optional<RoleLimit> roleLimit(long id) {
        return db.query(ROLE_LIMIT_SQL + " WHERE l.id = ?", ROLE_LIMIT, id).stream().findFirst();
    }

    public void saveRoleLimit(long chatbotId, long roleId, DocumentLimit limit, String actor) {
        if (db.update("UPDATE chatbot_role_limits SET all_documents = ?, granted_by = ? WHERE chatbot_id = ? AND role_id = ?",
                limit.allDocuments(), actor, chatbotId, roleId) == 0) {
            db.update("INSERT INTO chatbot_role_limits (chatbot_id, role_id, all_documents, granted_by, created_at) VALUES (?,?,?,?,?)",
                    chatbotId, roleId, limit.allDocuments(), actor, LocalDateTime.now());
        }
        long id = db.queryForObject("SELECT id FROM chatbot_role_limits WHERE chatbot_id = ? AND role_id = ?", Long.class, chatbotId, roleId);
        replace("chatbot_role_categories", "role_limit_id", "category_id", id, limit.categoryIds());
        replace("chatbot_role_documents", "role_limit_id", "document_id", id, limit.documentIds());
    }

    public void deleteRoleLimit(long id) {
        db.update("DELETE FROM chatbot_role_limits WHERE id = ?", id);
    }

    public Map<Long, List<Long>> categoriesByRoleLimit(Collection<Long> limitIds) {
        return grouped("SELECT role_limit_id, category_id FROM chatbot_role_categories WHERE role_limit_id IN ", limitIds);
    }

    public Map<Long, List<DocumentItem>> documentsByRoleLimit(Collection<Long> limitIds) {
        Map<Long, List<DocumentItem>> result = new LinkedHashMap<>();
        if (limitIds.isEmpty()) return result;
        db.query("SELECT dlink.role_limit_id, d.id, d.original_filename FROM chatbot_role_documents dlink"
                + " JOIN chatbot_role_limits l ON l.id = dlink.role_limit_id JOIN knowledge_documents d ON d.id = dlink.document_id"
                + " WHERE dlink.role_limit_id IN (" + marks(limitIds.size()) + ") AND " + IN_CHATBOT.formatted("l.chatbot_id")
                + " ORDER BY 1, 3, 2", rs -> {
            result.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>()).add(new DocumentItem(rs.getLong(2), rs.getString(3)));
        }, limitIds.toArray());
        return result;
    }

    /**
     * Resolves document IDs permitted by role-group limits for {@code roleIds} on {@code chatbotId}.
     * Returns {@code null} when no role restricts documents (or when any assigned role explicitly grants {@code all_documents = TRUE}).
     */
    public Set<Long> allowedDocumentsForRoles(long chatbotId, Collection<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) return null;
        List<Object> params = new ArrayList<>();
        params.add(chatbotId);
        params.addAll(roleIds);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, all_documents FROM chatbot_role_limits WHERE chatbot_id = ? AND role_id IN (" + marks(roleIds.size()) + ")",
                params.toArray());
        if (rows.isEmpty()) return null;
        List<Long> limitedIds = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (Boolean.TRUE.equals(row.get("all_documents"))) {
                return null;
            }
            limitedIds.add(((Number) row.get("id")).longValue());
        }
        if (limitedIds.isEmpty()) return null;
        List<Object> unionParams = new ArrayList<>(limitedIds);
        unionParams.addAll(limitedIds);
        String inMarks = marks(limitedIds.size());
        return new HashSet<>(db.queryForList(
                "SELECT l.document_id FROM document_category_links l"
                        + " JOIN chatbot_role_categories c ON c.category_id = l.category_id"
                        + " JOIN knowledge_documents d ON d.id = l.document_id"
                        + " WHERE d.enabled = TRUE AND c.role_limit_id IN (" + inMarks + ")"
                        + " UNION SELECT rd.document_id FROM chatbot_role_documents rd"
                        + " JOIN knowledge_documents d ON d.id = rd.document_id"
                        + " WHERE d.enabled = TRUE AND rd.role_limit_id IN (" + inMarks + ")",
                Long.class, unionParams.toArray()));
    }

    // ── Document-Level Exclusive Audience Restrictions (V16) ──────────────────

    /** All enabled document IDs belonging to {@code chatbotId} (global or assigned). */
    public Set<Long> allEnabledDocumentIds(long chatbotId) {
        return new LinkedHashSet<>(db.queryForList(
                "SELECT d.id FROM knowledge_documents d WHERE d.enabled = TRUE AND " + IN_CHATBOT.formatted("?"),
                Long.class, chatbotId));
    }

    /**
     * Strictly explicit, enabled, non-global, non-restricted document IDs assigned directly to {@code chatbotId}.
     * Used for isolated public unauthenticated chatbots so neither global nor restricted nor tag-overlapping
     * internal documents can ever leak into anonymous answers (A01).
     */
    public Set<Long> allPublicUnrestrictedDocumentIds(long chatbotId) {
        return new LinkedHashSet<>(db.queryForList(
                "SELECT d.id FROM knowledge_documents d"
                        + " JOIN knowledge_document_chatbots a ON a.document_id = d.id"
                        + " WHERE a.chatbot_id = ? AND d.enabled = TRUE"
                        + " AND d.global_scope = FALSE AND d.restricted_audience = FALSE",
                Long.class, chatbotId));
    }

    /** Enabled document IDs of {@code chatbotId} that have {@code restricted_audience = TRUE}. */
    public Set<Long> restrictedDocumentIds(long chatbotId) {
        return new LinkedHashSet<>(db.queryForList(
                "SELECT d.id FROM knowledge_documents d WHERE d.enabled = TRUE AND d.restricted_audience = TRUE AND " + IN_CHATBOT.formatted("?"),
                Long.class, chatbotId));
    }

    /** Restricted document IDs of {@code chatbotId} explicitly opened to {@code userId} or any of {@code roleIds}. */
    public Set<Long> permittedRestrictedDocumentIds(long chatbotId, long userId, Collection<Long> roleIds) {
        Set<Long> allowed = new HashSet<>(db.queryForList(
                "SELECT u.document_id FROM document_allowed_users u JOIN knowledge_documents d ON d.id = u.document_id"
                        + " WHERE u.user_id = ? AND d.enabled = TRUE AND d.restricted_audience = TRUE AND " + IN_CHATBOT.formatted("?"),
                Long.class, userId, chatbotId));
        if (roleIds != null && !roleIds.isEmpty()) {
            List<Object> params = new ArrayList<>();
            params.add(chatbotId);
            params.addAll(roleIds);
            allowed.addAll(db.queryForList(
                    "SELECT r.document_id FROM document_allowed_roles r JOIN knowledge_documents d ON d.id = r.document_id"
                            + " WHERE d.enabled = TRUE AND d.restricted_audience = TRUE AND " + IN_CHATBOT.formatted("?")
                            + " AND r.role_id IN (" + marks(roleIds.size()) + ")",
                    Long.class, params.toArray()));
        }
        return allowed;
    }

    public Map<Long, List<Long>> allowedRolesByDocument(Collection<Long> documentIds) {
        return grouped("SELECT document_id, role_id FROM document_allowed_roles WHERE document_id IN ", documentIds);
    }

    public Map<Long, List<String>> allowedUsersByDocument(Collection<Long> documentIds) {
        Map<Long, List<String>> result = new LinkedHashMap<>();
        if (documentIds == null || documentIds.isEmpty()) return result;
        db.query("SELECT a.document_id, u.username FROM document_allowed_users a JOIN users u ON u.id = a.user_id"
                + " WHERE a.document_id IN (" + marks(documentIds.size()) + ") ORDER BY 1, 2", rs -> {
            result.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2));
        }, documentIds.toArray());
        return result;
    }

    public void replaceDocumentAudience(long documentId, boolean restricted, Collection<Long> roleIds, Collection<Long> userIds) {
        db.update("UPDATE knowledge_documents SET restricted_audience = ? WHERE id = ?", restricted, documentId);
        if (!restricted) {
            db.update("DELETE FROM document_allowed_roles WHERE document_id = ?", documentId);
            db.update("DELETE FROM document_allowed_users WHERE document_id = ?", documentId);
        } else {
            replace("document_allowed_roles", "document_id", "role_id", documentId, roleIds);
            replace("document_allowed_users", "document_id", "user_id", documentId, userIds);
        }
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

    /** Single documents of each member that still belong to the chatbot of the member. */
    public Map<Long, List<DocumentItem>> documentsByMember(Collection<Long> memberIds) {
        Map<Long, List<DocumentItem>> result = new LinkedHashMap<>();
        if (memberIds.isEmpty()) return result;
        db.query("SELECT l.member_id, d.id, d.original_filename FROM chatbot_member_documents l"
                + " JOIN chatbot_members m ON m.id = l.member_id JOIN knowledge_documents d ON d.id = l.document_id"
                + " WHERE l.member_id IN (" + marks(memberIds.size()) + ") AND " + IN_CHATBOT.formatted("m.chatbot_id")
                + " ORDER BY 1, 3, 2", rs -> {
            result.computeIfAbsent(rs.getLong(1), key -> new ArrayList<>()).add(new DocumentItem(rs.getLong(2), rs.getString(3)));
        }, memberIds.toArray());
        return result;
    }

    /** A document open to every chatbot, or assigned to the given one. */
    private static final String IN_CHATBOT = """
            (d.global_scope OR EXISTS (SELECT 1 FROM knowledge_document_chatbots a WHERE a.document_id = d.id AND a.chatbot_id = %s))""";

    /** Enabled (active) documents of a chatbot whose file name contains every word (strictly scoped to this chatbot). */
    public List<DocumentItem> findDocuments(long chatbotId, String search, int limit) {
        List<Object> values = new ArrayList<>(List.of(chatbotId));
        String where = containing(TextSearch.sql("d.original_filename"), search, values);
        values.add(limit);
        List<DocumentItem> docs = db.query(
                "SELECT d.id, d.original_filename, d.global_scope FROM knowledge_documents d WHERE d.enabled = TRUE AND "
                        + IN_CHATBOT.formatted("?") + where + " ORDER BY d.original_filename, d.id LIMIT ?",
                (rs, i) -> new DocumentItem(rs.getLong(1), rs.getString(2), rs.getBoolean(3), List.of()), values.toArray());
        if (docs.isEmpty()) return docs;
        Map<Long, List<Long>> cats = categoriesByDocument(docs.stream().map(DocumentItem::id).toList());
        return docs.stream()
                .map(d -> new DocumentItem(d.id(), d.name(), d.globalScope(), cats.getOrDefault(d.id(), List.of())))
                .toList();
    }

    /** Only categories that actually have at least one enabled (active) document belonging to {@code chatbotId}, with doc counts. */
    public List<ScopedCategory> categoriesForChatbot(long chatbotId) {
        return db.query("""
                SELECT c.id, c.name, count(DISTINCT d.id) AS doc_count
                FROM document_categories c
                JOIN document_category_links l ON l.category_id = c.id
                JOIN knowledge_documents d ON d.id = l.document_id
                WHERE d.enabled = TRUE AND """ + IN_CHATBOT.formatted("?") + """
                GROUP BY c.id, c.name
                ORDER BY c.name
                """, (rs, i) -> new ScopedCategory(rs.getLong(1), rs.getString(2), rs.getInt(3)), chatbotId);
    }

    /** True when every id is a document of this chatbot. */
    public boolean areDocumentsOf(long chatbotId, Collection<Long> documentIds) {
        Set<Long> wanted = new LinkedHashSet<>(documentIds);
        if (wanted.isEmpty()) return true;
        List<Object> values = new ArrayList<>(List.of(chatbotId));
        values.addAll(wanted);
        return db.queryForObject("SELECT count(*) FROM knowledge_documents d WHERE " + IN_CHATBOT.formatted("?")
                + " AND d.id IN (" + marks(wanted.size()) + ")", Long.class, values.toArray()) == wanted.size();
    }

    /**
     * Enabled accounts whose name contains every word.
     *
     * @param departmentIds only accounts of these departments, or null for every account. A mobile number is searched
     *                      only without this restriction
     */
    public List<Person> findPeople(long chatbotId, String search, Collection<Long> departmentIds, int limit) {
        if (departmentIds != null && departmentIds.isEmpty()) return List.of();
        List<Object> values = new ArrayList<>(List.of(chatbotId));
        String where = "";
        if (departmentIds != null) {
            where = " AND EXISTS (SELECT 1 FROM user_departments ud WHERE ud.user_id = u.id AND ud.department_id IN ("
                    + marks(departmentIds.size()) + "))";
            values.addAll(departmentIds);
        }
        where += containing(TextSearch.sql("concat(u.full_name, ' ', u.username"
                + (departmentIds == null ? ", ' ', coalesce(u.mobile, '')" : "") + ")"), search, values);
        values.add(limit);
        return db.query("SELECT u.username, u.full_name, EXISTS (SELECT 1 FROM chatbot_members m WHERE m.user_id = u.id AND m.chatbot_id = ?)"
                + " FROM users u WHERE u.enabled" + where + " ORDER BY u.full_name, u.username LIMIT ?",
                (rs, i) -> new Person(rs.getString(1), rs.getString(2), rs.getBoolean(3)), values.toArray());
    }

    /**
     * Enabled user accounts matching a search query (full name, username, mobile, or email)
     * for the searchable chatbot-manager picker on {@code /admin/chatbots}.
     */
    public List<ManagerCandidate> findManagerCandidates(String search, int limit) {
        List<Object> values = new ArrayList<>();
        String where = containing(
                TextSearch.sql("concat(coalesce(u.full_name, ''), ' ', u.username, ' ', coalesce(u.mobile, ''), ' ', coalesce(u.email, ''))"),
                search, values);
        values.add(Math.max(1, Math.min(limit, 50)));
        List<Object[]> rawRows = db.query(
                "SELECT u.id, u.username, u.full_name, u.mobile FROM users u WHERE u.enabled = TRUE"
                        + where + " ORDER BY u.full_name, u.username LIMIT ?",
                (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)},
                values.toArray());
        if (rawRows.isEmpty()) {
            return List.of();
        }
        List<Long> userIds = rawRows.stream().map(r -> (Long) r[0]).toList();
        Map<Long, List<String>> deptsByUser = new LinkedHashMap<>();
        db.query("SELECT ud.user_id, d.name FROM user_departments ud JOIN departments d ON d.id = ud.department_id"
                        + " WHERE ud.user_id IN (" + marks(userIds.size()) + ") ORDER BY ud.user_id, d.name",
                rs -> {
                    deptsByUser.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2));
                },
                userIds.toArray());
        return rawRows.stream()
                .map(r -> {
                    Long uid = (Long) r[0];
                    String deptText = String.join("، ", deptsByUser.getOrDefault(uid, List.of()));
                    return new ManagerCandidate((String) r[1], (String) r[2], (String) r[3], deptText);
                })
                .toList();
    }

    // ── Categories ────────────────────────────────────────────────────────────

    public List<Category> categories() {
        return db.query("""
                SELECT c.id, c.name, (SELECT count(*) FROM document_category_links l WHERE l.category_id = c.id) AS documents,
                    ((SELECT count(*) FROM chatbot_member_categories m WHERE m.category_id = c.id)
                     + (SELECT count(*) FROM chatbot_role_categories rc WHERE rc.category_id = c.id)
                     + (SELECT count(*) FROM chatbot_department_categories dc WHERE dc.category_id = c.id)) AS members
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

    /** Backward-compatible overload without email. */
    public boolean createRequest(long chatbotId, Long userId, String fullName, String mobile, String note) {
        return createRequest(chatbotId, userId, fullName, null, mobile, note);
    }

    /** Stores a request unless the same person already waits for the same chatbot. */
    public boolean createRequest(long chatbotId, Long userId, String fullName, String email, String mobile, String note) {
        Long waiting = db.queryForObject("""
                SELECT count(*) FROM access_requests WHERE status = 'PENDING' AND chatbot_id = ? AND (user_id = ? OR mobile = ?)
                """, Long.class, chatbotId, userId == null ? -1L : userId, mobile == null ? "" : mobile);
        return waiting == 0 && db.update("""
                INSERT INTO access_requests (chatbot_id, user_id, full_name, email, mobile, note, created_at) VALUES (?,?,?,?,?,?,?)
                """, chatbotId, userId, fullName, email, mobile, note, LocalDateTime.now()) > 0;
    }

    /** True when another pending request with a different mobile number already claims {@code email}. */
    public boolean hasPendingEmailConflict(String email, String mobile) {
        if (email == null || email.isBlank()) return false;
        Long count = db.queryForObject(
                "SELECT count(*) FROM access_requests WHERE status = 'PENDING' AND LOWER(email) = LOWER(?) AND (mobile IS NULL OR mobile <> ?)",
                Long.class, email, mobile == null ? "" : mobile);
        return count != null && count > 0;
    }

    /** True when {@code mobile} already has at least one approved access request. */
    public boolean hasApprovedRequestForMobile(String mobile) {
        if (mobile == null || mobile.isBlank()) return false;
        Long count = db.queryForObject(
                "SELECT count(*) FROM access_requests WHERE status = 'APPROVED' AND mobile = ?",
                Long.class, mobile);
        return count != null && count > 0;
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
    private static final String REQUEST_TEXT = TextSearch.sql("concat(r.full_name, ' ', coalesce(r.email, ''), ' ', coalesce(r.mobile, ''), ' ', b.name)");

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
        return sql + containing(text, search, values);
    }

    /** One condition for each word of the search text. */
    private static String containing(String text, String search, List<Object> values) {
        StringBuilder sql = new StringBuilder();
        for (String pattern : TextSearch.patterns(search)) {
            sql.append(" AND ").append(text).append(" LIKE ? ESCAPE '\\'");
            values.add(pattern);
        }
        return sql.toString();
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
