-- One durable job per native document. Published state stays on knowledge_documents.
CREATE TABLE document_jobs (
    document_id bigint PRIMARY KEY REFERENCES knowledge_documents(id) ON DELETE CASCADE,
    kind varchar(16) DEFAULT 'INDEX' NOT NULL CHECK (kind IN ('INDEX','CATALOG','ENRICH')),
    state varchar(16) NOT NULL CHECK (state IN ('QUEUED','RUNNING','PAUSED','FAILED','DONE')),
    stage varchar(24) NOT NULL,
    priority integer DEFAULT 1 NOT NULL CHECK (priority BETWEEN 0 AND 2),
    progress integer DEFAULT 0 NOT NULL CHECK (progress BETWEEN 0 AND 100),
    attempts integer DEFAULT 0 NOT NULL,
    available_at timestamp DEFAULT CURRENT_TIMESTAMP NOT NULL,
    owner_token varchar(36),
    lease_until timestamp,
    failure varchar(500)
);
CREATE INDEX document_jobs_due ON document_jobs(state, priority, available_at);
CREATE INDEX knowledge_document_digest ON knowledge_documents(sha256);
INSERT INTO document_jobs(document_id,state,stage,available_at)
SELECT id,'QUEUED','WAITING',created_at FROM knowledge_documents
WHERE status IN ('QUEUED','EXTRACTING','EMBEDDING') AND stored_path NOT LIKE 'external://%';

-- Checkpoints are private to the worker. They never enter a RAG search until publication.
CREATE TABLE document_job_chunks (
    document_id bigint NOT NULL REFERENCES document_jobs(document_id) ON DELETE CASCADE,
    ordinal integer NOT NULL,
    chunk_id varchar(36) NOT NULL,
    fingerprint varchar(64) NOT NULL,
    content text NOT NULL,
    metadata text NOT NULL,
    embedding text NOT NULL,
    PRIMARY KEY(document_id, ordinal)
);
-- Serialize digest checks only during short registration transactions.
CREATE TABLE document_registration_lock (id integer PRIMARY KEY);
INSERT INTO document_registration_lock VALUES (1);
