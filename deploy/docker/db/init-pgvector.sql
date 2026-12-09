-- Automatically executed on initial database creation.
-- Enables the pgVector extension required by Spring AI's vector_store table.
CREATE EXTENSION IF NOT EXISTS vector;
