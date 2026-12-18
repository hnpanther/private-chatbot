package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Consolidated platform schema migration (V2) applied on top of the V1 relational baseline.
 *
 * <p>Unifies all post-V1 relational tables, columns, constraints, and indexes in a single
 * {@code classpath:db/migration} location (no separate {@code common}/{@code postgresql} folders).
 * PostgreSQL-specific {@code pgVector} tables, HNSW vector indexes, GIN full-text indexes, and
 * JSON expression indexes are applied automatically on PostgreSQL while remaining skipped on
 * in-memory H2 test runs.
 */
public class V2__PlatformSchema extends BaseJavaMigration {

    private static final String ALLOWED_PERMISSIONS = """
            'CHAT_USE', 'CHAT_VIEW_CITATIONS', 'CHAT_THINKING_TOGGLE', 'CHAT_ADVANCED_TOOLS',
            'CHAT_COPY_REPLY', 'CHAT_COPY_CODE', 'CHAT_DOWNLOAD_VISUAL', 'CHAT_ATTACH_FILE',
            'CHAT_DOWNLOAD_ATTACHMENT', 'CHAT_ATTACH_IMAGE', 'CHAT_VIEW_IMAGE_THUMBNAIL',
            'CHAT_DOWNLOAD_IMAGE', 'CHAT_VIEW_OCR_TEXT', 'CHAT_USE_IMAGE_OCR', 'CHAT_USE_IMAGE_VISION',
            'DEPT_MANAGE_CHATBOTS', 'DEPT_MANAGE_DOCUMENTS',
            'ADMIN_ALL_DEPARTMENTS', 'ADMIN_MANAGE_USERS', 'ADMIN_MANAGE_DEPARTMENTS',
            'ADMIN_MANAGE_API_KEYS', 'ADMIN_MANAGE_SETTINGS', 'ADMIN_AUDIT_CHATS',
            'ADMIN_MANAGE_ATTACHMENTS'
            """;

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        String product = connection.getMetaData().getDatabaseProductName();
        boolean isPostgres = product != null && product.toLowerCase(Locale.ROOT).contains("postgres");
        boolean isH2 = product != null && product.toLowerCase(Locale.ROOT).contains("h2");

        Map<String, String> placeholders = context.getConfiguration().getPlaceholders();
        String richJsonType = placeholders.getOrDefault("richJsonType", isPostgres ? "JSONB" : "JSON");
        int vectorDimensions = parseVectorDimensions(placeholders.get("vectorDimensions"));

        try (Statement st = connection.createStatement()) {
            // 1. Rich replies & per-chatbot LLM sampling/tuning parameters
            st.execute("ALTER TABLE chatbots ADD COLUMN charts_enabled BOOLEAN DEFAULT TRUE NOT NULL");
            st.execute("ALTER TABLE chatbots ADD COLUMN tables_enabled BOOLEAN DEFAULT TRUE NOT NULL");
            st.execute("ALTER TABLE chatbots ADD COLUMN diagrams_enabled BOOLEAN DEFAULT TRUE NOT NULL");
            st.execute("ALTER TABLE chatbots ADD COLUMN llm_temperature DOUBLE PRECISION");
            st.execute("ALTER TABLE chatbots ADD COLUMN llm_top_p DOUBLE PRECISION");
            st.execute("ALTER TABLE chatbots ADD COLUMN llm_frequency_penalty DOUBLE PRECISION");
            st.execute("ALTER TABLE chatbots ADD COLUMN llm_presence_penalty DOUBLE PRECISION");
            st.execute("ALTER TABLE chat_messages ADD COLUMN rich_blocks " + richJsonType);

            // 2. Per-group attachment upload policy & private chat attachments (with extracted text)
            st.execute("ALTER TABLE roles ADD COLUMN attachment_max_bytes bigint");
            st.execute("""
                    CREATE TABLE role_attachment_formats (
                        role_id bigint NOT NULL,
                        format_name varchar(20) NOT NULL,
                        PRIMARY KEY (role_id, format_name),
                        FOREIGN KEY (role_id) REFERENCES roles(id)
                    )
                    """);
            st.execute("""
                    CREATE TABLE chat_attachments (
                        id varchar(36) PRIMARY KEY,
                        owner_id bigint NOT NULL,
                        chatbot_id bigint NOT NULL,
                        session_id bigint,
                        draft_key varchar(36) NOT NULL,
                        display_name varchar(255) NOT NULL,
                        storage_key varchar(500) NOT NULL,
                        format_name varchar(20) NOT NULL,
                        size_bytes bigint NOT NULL,
                        sha256 varchar(64) NOT NULL,
                        state varchar(20) NOT NULL,
                        extracted_text text,
                        failure_message varchar(500),
                        created_at timestamp(6) NOT NULL,
                        updated_at timestamp(6) NOT NULL,
                        FOREIGN KEY (owner_id) REFERENCES users(id),
                        FOREIGN KEY (chatbot_id) REFERENCES chatbots(id),
                        FOREIGN KEY (session_id) REFERENCES chat_sessions(id)
                    )
                    """);
            st.execute("CREATE INDEX idx_chat_attachments_owner ON chat_attachments(owner_id)");
            st.execute("CREATE INDEX idx_chat_attachments_draft ON chat_attachments(owner_id, chatbot_id, draft_key)");
            st.execute("CREATE INDEX idx_chat_attachments_session ON chat_attachments(session_id)");

            // 3. Expand role_permissions CHECK constraint to all current Permission enum constants
            updateRolePermissionConstraint(connection, isH2);

            // 4. Document catalog metadata
            st.execute("""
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
                    )
                    """);
            st.execute("CREATE INDEX document_catalog_number ON document_metadata(document_type, normalized_number)");
            st.execute("CREATE INDEX document_catalog_scope ON knowledge_document_chatbots(chatbot_id, document_id)");

            // 5. Durable document processing jobs, staging checkpoints, and registration lock
            st.execute("""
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
                    )
                    """);
            st.execute("CREATE INDEX document_jobs_due ON document_jobs(state, priority, available_at)");
            st.execute("CREATE INDEX knowledge_document_digest ON knowledge_documents(sha256)");
            st.execute("""
                    INSERT INTO document_jobs(document_id, state, stage, available_at)
                    SELECT id, 'QUEUED', 'WAITING', created_at FROM knowledge_documents
                    WHERE status IN ('QUEUED','EXTRACTING','EMBEDDING') AND stored_path NOT LIKE 'external://%'
                    """);
            st.execute("""
                    CREATE TABLE document_job_chunks (
                        document_id bigint NOT NULL REFERENCES document_jobs(document_id) ON DELETE CASCADE,
                        ordinal integer NOT NULL,
                        chunk_id varchar(36) NOT NULL,
                        fingerprint varchar(64) NOT NULL,
                        content text NOT NULL,
                        metadata text NOT NULL,
                        embedding text NOT NULL,
                        PRIMARY KEY(document_id, ordinal)
                    )
                    """);
            st.execute("CREATE TABLE document_registration_lock (id integer PRIMARY KEY)");
            st.execute("INSERT INTO document_registration_lock VALUES (1)");

            // 6. Private attachment retrieval chunks
            st.execute("""
                    CREATE TABLE attachment_chunks (
                        id varchar(36) PRIMARY KEY,
                        attachment_id varchar(36) NOT NULL,
                        owner_id bigint NOT NULL,
                        session_id bigint,
                        chunk_index int NOT NULL,
                        location varchar(120),
                        content text NOT NULL,
                        search_text text NOT NULL,
                        FOREIGN KEY (attachment_id) REFERENCES chat_attachments(id) ON DELETE CASCADE,
                        FOREIGN KEY (owner_id) REFERENCES users(id),
                        FOREIGN KEY (session_id) REFERENCES chat_sessions(id)
                    )
                    """);
            st.execute("CREATE INDEX idx_attachment_chunks_owner ON attachment_chunks(owner_id, attachment_id, chunk_index)");
            st.execute("CREATE INDEX idx_attachment_chunks_session ON attachment_chunks(session_id)");

            // 7. Verified spreadsheet analysis snapshots & versioned reports
            st.execute("""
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
                    )
                    """);
            st.execute("CREATE INDEX idx_analysis_snapshots_owner ON analysis_snapshots(owner_id, created_at)");

            st.execute("""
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
                    )
                    """);
            st.execute("CREATE UNIQUE INDEX uq_analysis_reports_version ON analysis_reports(snapshot_id, version)");
            st.execute("CREATE INDEX idx_analysis_reports_owner ON analysis_reports(owner_id, created_at)");

            // 8. Per-chatbot delegated group grants
            st.execute("""
                    CREATE TABLE chatbot_role_grants (
                        id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                        role_id bigint NOT NULL REFERENCES roles(id) ON DELETE CASCADE,
                        chatbot_id bigint NOT NULL REFERENCES chatbots(id) ON DELETE CASCADE,
                        can_manage_rag boolean DEFAULT false NOT NULL,
                        can_edit_settings boolean DEFAULT false NOT NULL,
                        can_audit_chats boolean DEFAULT false NOT NULL,
                        UNIQUE (role_id, chatbot_id)
                    )
                    """);
            st.execute("CREATE INDEX idx_chatbot_role_grants_role ON chatbot_role_grants(role_id)");
            st.execute("CREATE INDEX idx_chatbot_role_grants_bot ON chatbot_role_grants(chatbot_id)");

            // 9. PostgreSQL-specific pgVector tables, HNSW indexes, GIN full-text index, and expression indexes
            if (isPostgres) {
                migratePostgresVectorObjects(st, vectorDimensions);
            }
        }
    }

    private static void updateRolePermissionConstraint(Connection connection, boolean isH2) throws Exception {
        String query = isH2
                ? "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS "
                  + "WHERE UPPER(TABLE_NAME) = 'ROLE_PERMISSIONS' AND CONSTRAINT_TYPE = 'CHECK'"
                : "SELECT constraint_name FROM information_schema.table_constraints "
                  + "WHERE table_name = 'role_permissions' AND constraint_type = 'CHECK'";

        List<String> names = new ArrayList<>();
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery(query)) {
            while (rows.next()) {
                names.add(rows.getString(1));
            }
        }
        try (Statement st = connection.createStatement()) {
            for (String name : names) {
                st.execute("ALTER TABLE role_permissions DROP CONSTRAINT " + name);
            }
            st.execute("ALTER TABLE role_permissions ADD CONSTRAINT role_permissions_known CHECK (permission IN ("
                    + ALLOWED_PERMISSIONS + "))");
        }
    }

    private static void migratePostgresVectorObjects(Statement st, int vectorDimensions) throws Exception {
        st.execute("CREATE EXTENSION IF NOT EXISTS vector");

        st.execute("""
                CREATE TABLE IF NOT EXISTS vector_store (
                    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    content text,
                    metadata json,
                    embedding vector(%d)
                )
                """.formatted(vectorDimensions));

        st.execute("""
                DO $$
                BEGIN
                    IF (SELECT format_type(atttypid, atttypmod) FROM pg_attribute
                        WHERE attrelid = 'vector_store'::regclass AND attname = 'embedding' AND NOT attisdropped)
                        IS DISTINCT FROM 'vector(%d)' THEN
                        RAISE EXCEPTION 'Existing vector_store.embedding does not match the configured dimensions (%d)';
                    END IF;
                END
                $$
                """.formatted(vectorDimensions, vectorDimensions));

        st.execute("""
                CREATE INDEX IF NOT EXISTS spring_ai_vector_index
                    ON vector_store USING hnsw (embedding vector_cosine_ops)
                """);

        // Full-text GIN index matching RagTextRepository's Persian/Arabic normalization expression
        st.execute("""
                CREATE INDEX IF NOT EXISTS vector_store_text_idx ON vector_store USING gin (
                    to_tsvector('simple', translate(coalesce(content, '') || ' ' || coalesce(metadata->>'source', ''),
                                    'كيى۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩‌_', 'کیی01234567890123456789  '))
                )
                """);

        // Document ID lookup index for catalog QA and cover-page lookups
        st.execute("CREATE INDEX IF NOT EXISTS vector_store_document_idx ON vector_store ((metadata->>'document_id'))");

        // Composite expression index for same-section neighbor chunk expansion (Phase R1.4)
        st.execute("""
                CREATE INDEX IF NOT EXISTS vector_store_doc_chunk_idx
                    ON vector_store ((metadata->>'document_id'), ((metadata->>'chunk_index')::int))
                    WHERE (metadata->>'chunk_index') ~ '^[0-9]+$'
                """);

        // Private attachment semantic vector column and HNSW index
        st.execute("ALTER TABLE attachment_chunks ADD COLUMN embedding vector(" + vectorDimensions + ")");
        st.execute("""
                CREATE INDEX IF NOT EXISTS attachment_chunks_embedding_idx
                    ON attachment_chunks USING hnsw (embedding vector_cosine_ops)
                """);
    }

    private static int parseVectorDimensions(String raw) {
        if (raw == null || raw.isBlank()) {
            return 1024;
        }
        int parsed = Integer.parseInt(raw.trim());
        if (parsed <= 0 || parsed > 16_000) {
            throw new IllegalArgumentException("Invalid vectorDimensions placeholder: " + raw);
        }
        return parsed;
    }
}
