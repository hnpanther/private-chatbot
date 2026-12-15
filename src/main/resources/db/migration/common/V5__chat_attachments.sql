-- Private chat files and the per-group upload policy. Bytes stay on local disk.

ALTER TABLE roles ADD COLUMN attachment_max_bytes bigint;

CREATE TABLE role_attachment_formats (
    role_id bigint NOT NULL,
    format_name varchar(20) NOT NULL,
    PRIMARY KEY (role_id, format_name),
    FOREIGN KEY (role_id) REFERENCES roles(id)
);

CREATE TABLE chat_attachments (
    id varchar(36) PRIMARY KEY,
    owner_id bigint NOT NULL,
    chatbot_id bigint NOT NULL,
    session_id bigint,
    draft_key varchar(36) NOT NULL,
    display_name varchar(255) NOT NULL,
    storage_key varchar(500) NOT NULL,
    format_name varchar(20) NOT NULL,
    size_bytes bigint NOT NULL,
    sha256 varchar(64) NOT NULL,
    state varchar(20) NOT NULL,
    created_at timestamp(6) NOT NULL,
    updated_at timestamp(6) NOT NULL,
    FOREIGN KEY (owner_id) REFERENCES users(id),
    FOREIGN KEY (chatbot_id) REFERENCES chatbots(id),
    FOREIGN KEY (session_id) REFERENCES chat_sessions(id)
);

CREATE INDEX idx_chat_attachments_owner ON chat_attachments(owner_id);
CREATE INDEX idx_chat_attachments_draft ON chat_attachments(owner_id, chatbot_id, draft_key);
CREATE INDEX idx_chat_attachments_session ON chat_attachments(session_id);
