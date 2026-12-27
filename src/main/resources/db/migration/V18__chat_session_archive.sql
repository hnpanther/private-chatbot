-- Soft-delete archiving metadata for user-deleted chat sessions.
-- Archived sessions are hidden from regular users and delegated auditors, visible strictly to ROLE_ADMIN,
-- and automatically purged by the nightly retention job according to app_settings (chat.archive.retention-days).
ALTER TABLE chat_sessions ADD COLUMN archived_at TIMESTAMP NULL;
ALTER TABLE chat_sessions ADD COLUMN archived_by VARCHAR(150) NULL;

CREATE INDEX idx_chat_sessions_archived_at ON chat_sessions (archived_at);
