-- One physical file per row. Logical groups are resolved only after chatbot authorization.
CREATE TABLE document_metadata (
    document_id bigint PRIMARY KEY REFERENCES knowledge_documents(id) ON DELETE CASCADE,
    document_type varchar(32) NOT NULL,
    document_number varchar(100) NOT NULL,
    normalized_number varchar(100) NOT NULL,
    title varchar(500) NOT NULL,
    subject varchar(1000) NOT NULL,
    revision varchar(50) NOT NULL,
    summary text NOT NULL,
    keywords text NOT NULL,
    attributes text NOT NULL,
    confidence integer NOT NULL CHECK (confidence BETWEEN 0 AND 100),
    verified boolean NOT NULL DEFAULT false,
    source_page varchar(100) NOT NULL,
    updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX document_catalog_number ON document_metadata(document_type, normalized_number);
CREATE INDEX document_catalog_scope ON knowledge_document_chatbots(chatbot_id, document_id);
