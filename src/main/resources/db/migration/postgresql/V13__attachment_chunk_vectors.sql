-- Semantic search for private passages. Lexical search does not use this column.
ALTER TABLE attachment_chunks ADD COLUMN embedding vector(${vectorDimensions});

CREATE INDEX IF NOT EXISTS attachment_chunks_embedding_idx
    ON attachment_chunks USING hnsw (embedding vector_cosine_ops);
