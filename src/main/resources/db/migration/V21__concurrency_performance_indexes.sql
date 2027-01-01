-- V21: High-concurrency composite indexes targeting 100+ simultaneous active users (H2 & PostgreSQL 18 portable).

-- Hot chat sidebar listing (user + bot + non-archived ordered by pinned desc, updated_at desc)
CREATE INDEX IF NOT EXISTS idx_chat_sessions_user_bot_pin_upd
    ON chat_sessions (user_id, chatbot_id, archived_at, pinned DESC, updated_at DESC);

-- Hot cross-chatbot recent session listing for a user
CREATE INDEX IF NOT EXISTS idx_chat_sessions_user_arch_upd
    ON chat_sessions (user_id, archived_at, updated_at DESC);

-- Private attachment extraction queue polling & owner quota checks
CREATE INDEX IF NOT EXISTS idx_chat_attachments_state_created
    ON chat_attachments (state, created_at);

CREATE INDEX IF NOT EXISTS idx_chat_attachments_owner_state
    ON chat_attachments (owner_id, state);

-- Fast ACL pre-filtering for enabled / restricted / global knowledge documents
CREATE INDEX IF NOT EXISTS idx_knowledge_documents_enabled_acl
    ON knowledge_documents (enabled, restricted_audience, global_scope);

-- Fast per-user chatbot membership lookup and reverse department->user lookup
CREATE INDEX IF NOT EXISTS idx_chatbot_members_user_enabled
    ON chatbot_members (user_id, access_enabled, chatbot_id);

CREATE INDEX IF NOT EXISTS idx_user_departments_dept_user
    ON user_departments (department_id, user_id);
