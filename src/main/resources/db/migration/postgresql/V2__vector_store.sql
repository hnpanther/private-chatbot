-- Keep existing embeddings and indexes when adopting a Spring AI managed store.
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS vector_store (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    content text,
    metadata json,
    embedding vector(${vectorDimensions})
);

-- A different embedding width requires deliberate re-embedding of existing data.
DO $$
BEGIN
    IF (SELECT format_type(atttypid, atttypmod) FROM pg_attribute
        WHERE attrelid = 'vector_store'::regclass AND attname = 'embedding' AND NOT attisdropped)
        IS DISTINCT FROM 'vector(${vectorDimensions})' THEN
        RAISE EXCEPTION 'Existing vector_store.embedding does not match the configured dimensions';
    END IF;
END
$$;

CREATE INDEX IF NOT EXISTS spring_ai_vector_index
    ON vector_store USING hnsw (embedding vector_cosine_ops);
