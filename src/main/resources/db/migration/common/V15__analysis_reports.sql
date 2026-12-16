-- Versioned workbook and PDF reports. Bytes are rendered from the stored calculation.
-- prior_id is not a foreign key so deleting a snapshot can remove every version together.

CREATE TABLE analysis_reports (
    id varchar(36) PRIMARY KEY,
    owner_id bigint NOT NULL,
    snapshot_id varchar(36) NOT NULL,
    session_id bigint,
    version integer NOT NULL,
    prior_id varchar(36),
    language varchar(8) NOT NULL,
    xlsx_state varchar(16) NOT NULL,
    pdf_state varchar(16) NOT NULL,
    xlsx_failure varchar(80),
    pdf_failure varchar(80),
    created_at timestamp(6) NOT NULL,
    FOREIGN KEY (owner_id) REFERENCES users(id),
    FOREIGN KEY (snapshot_id) REFERENCES analysis_snapshots(id) ON DELETE CASCADE,
    FOREIGN KEY (session_id) REFERENCES chat_sessions(id)
);

CREATE UNIQUE INDEX uq_analysis_reports_version ON analysis_reports(snapshot_id, version);
CREATE INDEX idx_analysis_reports_owner ON analysis_reports(owner_id, created_at);
