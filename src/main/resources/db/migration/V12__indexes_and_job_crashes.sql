-- 1. Indexes for the lists, the token quota and the cleanup jobs. PostgreSQL creates none for foreign keys.
CREATE INDEX IF NOT EXISTS idx_chat_messages_session ON chat_messages (session_id, created_at);
CREATE INDEX IF NOT EXISTS idx_chat_messages_created ON chat_messages (created_at);
CREATE INDEX IF NOT EXISTS idx_chat_sessions_user ON chat_sessions (user_id, chatbot_id, updated_at);
CREATE INDEX IF NOT EXISTS idx_chat_sessions_chatbot ON chat_sessions (chatbot_id);
CREATE INDEX IF NOT EXISTS idx_chat_sessions_updated ON chat_sessions (updated_at);
CREATE INDEX IF NOT EXISTS idx_knowledge_documents_department ON knowledge_documents (department_id);
CREATE INDEX IF NOT EXISTS idx_knowledge_documents_status ON knowledge_documents (status, created_at);
CREATE INDEX IF NOT EXISTS idx_chatbots_department ON chatbots (department_id);
CREATE INDEX IF NOT EXISTS idx_chat_attachments_created ON chat_attachments (created_at);
CREATE INDEX IF NOT EXISTS idx_otp_challenges_expires ON otp_challenges (expires_at);

-- 2. How often a document stopped the whole server while it was processed. Retries during an outage of Tika do not
--    count, so a document is given up only after repeated crashes.
ALTER TABLE document_jobs ADD COLUMN crashes integer DEFAULT 0 NOT NULL;
