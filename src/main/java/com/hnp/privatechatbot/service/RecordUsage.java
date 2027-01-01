package com.hnp.privatechatbot.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Refuses to delete a record that other data refers to, and names that data. Conversations, files and audit
 * entries are therefore never lost or left without an owner as a side effect of deleting something else.
 */
@Component
@RequiredArgsConstructor
public class RecordUsage {

    private final JdbcTemplate db;

    /** One kind of related data: its Persian name and a count query with a single parameter. */
    private record Check(String label, String sql, Object key) {}

    /** The username is checked as well, because documents and audit entries store it as text. */
    public void requireUnusedUser(Long id, String username) {
        require(username, "به‌جای حذف، کاربر را غیرفعال کنید.", List.of(
                new Check("گفتگو", "SELECT count(*) FROM chat_sessions WHERE user_id = ?", id),
                new Check("پیوست گفتگو", "SELECT count(*) FROM chat_attachments WHERE owner_id = ?", id),
                new Check("سند بارگذاری‌شده", "SELECT count(*) FROM knowledge_documents WHERE uploaded_by = ?", username),
                new Check("گزارش دیتابیس", "SELECT count(*) FROM data_reports WHERE updated_by = ?", username),
                new Check("اجرای گزارش", "SELECT count(*) FROM data_report_runs WHERE username = ?", username),
                new Check("کلید API", "SELECT count(*) FROM api_keys WHERE created_by = ?", username),
                new Check("چت‌بات تحت مدیریت", "SELECT count(*) FROM chatbot_managers WHERE user_id = ?", id),
                new Check("دسترسی چت‌بات", "SELECT count(*) FROM chatbot_members WHERE user_id = ?", id),
                new Check("درخواست دسترسی", "SELECT count(*) FROM access_requests WHERE user_id = ?", id),
                new Check("دسترسی اختصاصی سند", "SELECT count(*) FROM document_allowed_users WHERE user_id = ?", id),
                new Check("تیکت پشتیبانی", "SELECT count(*) FROM support_tickets WHERE user_id = ?", id),
                new Check("پیام تیکت", "SELECT count(*) FROM ticket_messages WHERE author_id = ?", id)));
    }

    public void requireUnusedChatBot(Long id, String name) {
        require(name, "به‌جای حذف، چت‌بات را غیرفعال کنید.", List.of(
                new Check("گفتگو", "SELECT count(*) FROM chat_sessions WHERE chatbot_id = ?", id),
                new Check("پیوست گفتگو", "SELECT count(*) FROM chat_attachments WHERE chatbot_id = ?", id),
                new Check("سند متصل", "SELECT count(*) FROM knowledge_document_chatbots WHERE chatbot_id = ?", id),
                new Check("گزارش دیتابیس", "SELECT count(*) FROM data_report_chatbots WHERE chatbot_id = ?", id),
                new Check("روز مصرف عمومی", "SELECT count(*) FROM public_chat_usage WHERE chatbot_id = ?", id),
                new Check("کاربر عضو", "SELECT count(*) FROM chatbot_members WHERE chatbot_id = ?", id),
                new Check("محدودیت گروهی اسناد", "SELECT count(*) FROM chatbot_role_limits WHERE chatbot_id = ?", id),
                new Check("درخواست دسترسی", "SELECT count(*) FROM access_requests WHERE chatbot_id = ?", id),
                new Check("تیکت پشتیبانی", "SELECT count(*) FROM support_tickets WHERE chatbot_id = ?", id),
                new Check("سؤال آزمون کیفیت", "SELECT count(*) FROM test_questions WHERE chatbot_id = ?", id)));
    }

    public void requireUnusedDepartment(Long id, String name) {
        require(name, "ابتدا این موارد را به واحد دیگری منتقل کنید.", List.of(
                new Check("واحد زیرمجموعه", "SELECT count(*) FROM departments WHERE parent_id = ?", id),
                new Check("کاربر", "SELECT count(*) FROM user_departments WHERE department_id = ?", id),
                new Check("چت‌بات", "SELECT count(*) FROM chatbots WHERE department_id = ?", id),
                new Check("چت‌بات مشترک", "SELECT count(*) FROM chatbot_departments WHERE department_id = ?", id),
                new Check("سند", "SELECT count(*) FROM knowledge_documents WHERE department_id = ?", id),
                new Check("گزارش دیتابیس", "SELECT count(*) FROM data_report_departments WHERE department_id = ?", id)));
    }

    public void requireUnusedRole(Long id, String name) {
        require(name, "ابتدا گروه این کاربران را تغییر دهید.", List.of(
                new Check("کاربر", "SELECT count(*) FROM user_roles WHERE role_id = ?", id),
                new Check("محدودیت اسناد چت‌بات", "SELECT count(*) FROM chatbot_role_limits WHERE role_id = ?", id),
                new Check("دسترسی اختصاصی سند", "SELECT count(*) FROM document_allowed_roles WHERE role_id = ?", id)));
    }

    private void require(String name, String advice, List<Check> checks) {
        List<String> found = new ArrayList<>();
        for (Check check : checks) {
            Long count = db.queryForObject(check.sql(), Long.class, check.key());
            if (count != null && count > 0) {
                found.add(count + " " + check.label());
            }
        }
        if (!found.isEmpty()) {
            throw new IllegalStateException("«" + name + "» استفاده شده و قابل حذف نیست. اطلاعات مرتبط: "
                    + String.join("، ", found) + ". " + advice);
        }
    }

    /** For data that was added between the check and the deletion. The foreign key refused the deletion. */
    static IllegalStateException refusedByDatabase(Throwable cause) {
        return new IllegalStateException("این مورد استفاده شده و قابل حذف نیست.", cause);
    }
}
