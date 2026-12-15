-- Restrict document QA and cover-page lookups before ranking.
CREATE INDEX IF NOT EXISTS vector_store_document_idx ON vector_store ((metadata->>'document_id'));
