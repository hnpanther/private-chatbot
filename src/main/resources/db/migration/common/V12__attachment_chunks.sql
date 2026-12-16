-- Private attachment passages. They are not rows of the organizational vector_store.

CREATE TABLE attachment_chunks (
    id varchar(36) PRIMARY KEY,
    attachment_id varchar(36) NOT NULL,
    owner_id bigint NOT NULL,
    session_id bigint,
    chunk_index int NOT NULL,
    location varchar(120),
    content text NOT NULL,
    search_text text NOT NULL,
    FOREIGN KEY (attachment_id) REFERENCES chat_attachments(id) ON DELETE CASCADE,
    FOREIGN KEY (owner_id) REFERENCES users(id),
    FOREIGN KEY (session_id) REFERENCES chat_sessions(id)
);

CREATE INDEX idx_attachment_chunks_owner ON attachment_chunks(owner_id, attachment_id, chunk_index);
CREATE INDEX idx_attachment_chunks_session ON attachment_chunks(session_id);
