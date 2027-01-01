package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * A named conversation thread between one user and one chatbot.
 * The title is derived from the first user message and is used in the session history sidebar.
 */
@Entity
@Table(name = "chat_sessions")
@Data
@NoArgsConstructor
public class ChatSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Display title — set to the first 60 characters of the opening message. */
    @Column(length = 300)
    private String title;

    /** Pinned conversations appear at the top of the user's session history sidebar. */
    @Column(name = "pinned", nullable = false, columnDefinition = "boolean default false")
    private boolean pinned = false;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    /** Updated on every message so the session list can sort by most-recent activity. */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    /** Timestamp when the owner soft-deleted this conversation into the admin-only archive; null while active. */
    @Column(name = "archived_at")
    private LocalDateTime archivedAt;

    /** Username of the actor who deleted (archived) this conversation; null while active. */
    @Column(name = "archived_by", length = 150)
    private String archivedBy;

    /** Optional personal folder name assigned by the owner to organize conversations in the sidebar (Phase 12). */
    @Column(name = "folder_name", length = 80)
    private String folderName;

    /** Returns true when this conversation was deleted by its owner and resides in the admin-only archive. */
    public boolean isArchived() {
        return archivedAt != null;
    }

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "chatbot_id", nullable = false)
    private ChatBot chatBot;

    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    @OneToMany(mappedBy = "session", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("createdAt ASC")
    private List<ChatMessage> messages = new ArrayList<>();

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
