package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;

/**
 * Represents a knowledge base document uploaded through the admin UI, stored on local disk
 * inside the configured {@code data/} directory, extracted via Apache Tika 4.1 (or direct UTF-8
 * text reading), chunked, and embedded into pgVector ({@code vector_store}).
 *
 * <p>Scoping rules:
 * <ul>
 *   <li>When {@code globalScope == true}, the document's vector chunks are searchable by every
 *       RAG-enabled chatbot in the system.</li>
 *   <li>When {@code globalScope == false}, the document's vector chunks are restricted exclusively
 *       to the chatbots listed in {@link #assignedChatBots}.</li>
 * </ul>
 */
@Entity
@Table(name = "knowledge_documents")
@Data
@NoArgsConstructor
public class KnowledgeDocument {

    /** Lifecycle state of asynchronous background extraction and embedding. */
    public enum Status {
        QUEUED,
        EXTRACTING,
        EMBEDDING,
        INDEXED,
        FAILED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Sanitized original filename displayed in the admin table and RAG source citations. */
    @Column(name = "original_filename", nullable = false, length = 300)
    private String originalFilename;

    /** Relative path inside the local {@code data/} storage directory. */
    @Column(name = "stored_path", nullable = false, length = 600)
    private String storedPath;

    /** Detected or declared MIME content type (e.g., {@code application/pdf}). */
    @Column(name = "content_type", length = 150)
    private String contentType;

    /** Lowercase file extension without leading dot (e.g., {@code pdf}, {@code docx}, {@code txt}). */
    @Column(name = "file_extension", length = 24)
    private String fileExtension;

    /** Size of the stored file in bytes. */
    @Column(name = "file_size", nullable = false)
    private long fileSize;

    /** Hex-encoded SHA-256 digest computed while streaming the upload to disk. */
    @Column(name = "sha256", length = 64)
    private String sha256;

    /**
     * When true, this document is shared globally across all RAG-enabled chatbots.
     * When false, only chatbots in {@link #assignedChatBots} retrieve chunks from this file.
     */
    @Column(name = "global_scope", nullable = false, columnDefinition = "boolean default false")
    private boolean globalScope = false;

    /**
     * When true, only users explicitly granted access (directly or via an allowed role group),
     * plus {@code ROLE_ADMIN} and department/chatbot managers, can retrieve this document (Flyway V16).
     * Changed only by {@code ChatbotAccessRepository.replaceDocumentAudience}. Not updatable here, because a job that
     * saves an older copy of this entity would otherwise open the document to everybody.
     */
    @Column(name = "restricted_audience", nullable = false, updatable = false, columnDefinition = "boolean default false")
    private boolean restrictedAudience = false;

    /**
     * When false, no chatbot uses this document. The file, chunks and embeddings stay stored,
     * so enabling it again needs no extraction or embedding.
     */
    @Column(name = "enabled", nullable = false, columnDefinition = "boolean default true")
    private boolean enabled = true;

    /**
     * Validity of a controlled document. A superseded revision is used only for questions about earlier revisions,
     * and a draft is never used.
     */
    public enum Validity { VALID, SUPERSEDED, DRAFT }

    @Enumerated(EnumType.STRING)
    @Column(name = "validity", nullable = false, length = 16)
    private Validity validity = Validity.VALID;

    /** True when a person chose {@link #validity}. {@code DocumentValidityService} never changes such a value. */
    @Column(name = "validity_locked", nullable = false, columnDefinition = "boolean default false")
    private boolean validityLocked = false;

    /** Specific chatbots allowed to retrieve RAG chunks from this document when {@code !globalScope}. */
    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(
            name = "knowledge_document_chatbots",
            joinColumns = @JoinColumn(name = "document_id"),
            inverseJoinColumns = @JoinColumn(name = "chatbot_id")
    )
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private Set<ChatBot> assignedChatBots = new HashSet<>();

    /** Optional owning department used for {@code ROLE_DEPT_ADMIN} authorization boundaries. */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "department_id")
    private Department department;

    /** Username of the administrator who uploaded the file. */
    @Column(name = "uploaded_by", length = 120)
    private String uploadedBy;

    /** Optional API key ID that ingested this document via {@code /api/v1/external/**}; null for native UI uploads (A09). */
    @Column(name = "created_by_api_key_id")
    private Long createdByApiKeyId;

    /** Optional comma-separated external filter tags persisted across re-indexing and scope refreshes (A29). */
    @Column(name = "external_tags", length = 1000)
    private String externalTags;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private Status status = Status.QUEUED;

    /** Number of overlapping text chunks embedded into {@code vector_store}. */
    @Column(name = "chunk_count", nullable = false)
    private int chunkCount = 0;

    /** Number of pages/slides/sheets reported by Tika (0 for unstructured text files). */
    @Column(name = "page_count", nullable = false)
    private int pageCount = 0;

    /** True if Tesseract OCR was invoked during extraction (images or scanned/garbled PDFs). */
    @Column(name = "ocr_used", nullable = false, columnDefinition = "boolean default false")
    private boolean ocrUsed = false;

    /** Total normalized character length extracted from the file. */
    @Column(name = "extracted_chars", nullable = false)
    private long extractedChars = 0L;

    /**
     * Comma-separated UUIDs of chunks inserted into {@code vector_store} for this document,
     * allowing deterministic deletion prior to re-indexing or document removal.
     */
    @Column(name = "vector_chunk_ids", columnDefinition = "TEXT")
    private String vectorChunkIds;

    /** Safe, markup-stripped failure summary when {@code status == FAILED}. */
    @Column(name = "error_message", length = 1000)
    private String errorMessage;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @Column(name = "indexed_at")
    private LocalDateTime indexedAt;

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
