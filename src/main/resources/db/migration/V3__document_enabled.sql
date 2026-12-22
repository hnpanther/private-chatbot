-- A disabled knowledge document keeps its file, chunks and embeddings but is excluded from every answer.
ALTER TABLE knowledge_documents ADD COLUMN enabled boolean DEFAULT TRUE NOT NULL;
