package com.hnp.privatechatbot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One passage of a private chat file. The row belongs to the file owner and, once the
 * draft is claimed, to that conversation. It is never written to {@code vector_store}.
 */
@Entity
@Table(name = "attachment_chunks")
@Data
@NoArgsConstructor
public class AttachmentChunk {

    @Id
    @Column(length = 36)
    private String id;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "attachment_id", nullable = false)
    private ChatAttachment attachment;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private User owner;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "session_id")
    private ChatSession session;

    @Column(name = "chunk_index", nullable = false)
    private int chunkIndex;

    @Column(length = 120)
    private String location;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String content;

    /** Folded text kept for diagnostics. Matching itself uses the same Java rules as organizational search. */
    @Column(name = "search_text", nullable = false, columnDefinition = "TEXT")
    private String searchText;
}
