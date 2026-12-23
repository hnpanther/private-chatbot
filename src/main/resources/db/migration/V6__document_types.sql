-- Document types are managed by the administrator, and a document can have several of them.
-- normalized_name is TextSearch.compact(name). It rejects a second type that differs only in spacing or letter variants.
CREATE TABLE document_types (
    code varchar(32) PRIMARY KEY,
    name varchar(100) NOT NULL,
    normalized_name varchar(100) NOT NULL,
    CONSTRAINT document_types_name_key UNIQUE (normalized_name)
);

-- Codes used by the automatic cover extraction.
INSERT INTO document_types (code, name, normalized_name) VALUES
    ('TENDER', 'مناقصه', 'مناقصه'),
    ('CONTRACT', 'قرارداد', 'قرارداد'),
    ('POLICY', 'آیین نامه', 'اییننامه'),
    ('PROCEDURE', 'دستورالعمل', 'دستورالعمل'),
    ('LETTER', 'نامه', 'نامه'),
    ('SOFTWARE', 'نرم افزار', 'نرمافزار'),
    ('EQUIPMENT', 'تجهیزات', 'تجهیزات'),
    ('OTHER', 'سند', 'سند');

-- The type reference has no cascade on purpose: the database refuses to delete a type that is in use.
CREATE TABLE document_type_links (
    document_id bigint NOT NULL,
    type_code varchar(32) NOT NULL,
    PRIMARY KEY (document_id, type_code),
    CONSTRAINT document_type_links_document_fkey FOREIGN KEY (document_id) REFERENCES knowledge_documents(id) ON DELETE CASCADE,
    CONSTRAINT document_type_links_type_fkey FOREIGN KEY (type_code) REFERENCES document_types(code)
);
CREATE INDEX idx_document_type_links_type ON document_type_links (type_code);

-- document_metadata.document_type stays as the main type. Existing documents keep it as their only type.
INSERT INTO document_type_links (document_id, type_code)
SELECT document_id, document_type FROM document_metadata;
