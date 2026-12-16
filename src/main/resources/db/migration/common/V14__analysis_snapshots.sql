-- Immutable verified spreadsheet results. They are not organizational knowledge.

CREATE TABLE analysis_snapshots (
    id varchar(36) PRIMARY KEY,
    owner_id bigint NOT NULL,
    attachment_id varchar(36) NOT NULL,
    session_id bigint,
    sha256 varchar(64) NOT NULL,
    sheet_name varchar(120),
    plan_json text NOT NULL,
    result_json text NOT NULL,
    created_at timestamp(6) NOT NULL,
    FOREIGN KEY (owner_id) REFERENCES users(id),
    FOREIGN KEY (attachment_id) REFERENCES chat_attachments(id) ON DELETE CASCADE,
    FOREIGN KEY (session_id) REFERENCES chat_sessions(id)
);

CREATE INDEX idx_analysis_snapshots_owner ON analysis_snapshots(owner_id, created_at);
