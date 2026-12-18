package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Delegated management grant binding an access group ({@link Role}) to a specific {@link ChatBot}.
 *
 * <p>Enables administrators to create a chatbot (e.g., "Tender Bot") and delegate scoped operational
 * ownership to a dedicated user group (e.g., "Tender Managers") with independent toggles for:
 * <ul>
 *   <li>{@link #canManageRag} — Upload, assign/detach, re-index, and delete RAG documents for this chatbot</li>
 *   <li>{@link #canEditSettings} — Edit safe operational chatbot settings (prompt, description, toggles)
 *       without creating/deleting chatbots or altering LLM infrastructure endpoints/keys</li>
 *   <li>{@link #canAuditChats} — Inspect conversations that users have had with this specific chatbot</li>
 * </ul>
 */
@Entity
@Table(
        name = "chatbot_role_grants",
        uniqueConstraints = @UniqueConstraint(columnNames = {"role_id", "chatbot_id"})
)
@Data
@NoArgsConstructor
public class ChatbotRoleGrant {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "role_id", nullable = false)
    private Role role;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "chatbot_id", nullable = false)
    private ChatBot chatBot;

    /** Allows members of the role to add, remove, and re-index RAG files scoped to this chatbot. */
    @Column(name = "can_manage_rag", nullable = false)
    private boolean canManageRag = false;

    /** Allows members of the role to edit safe operational settings of this chatbot. */
    @Column(name = "can_edit_settings", nullable = false)
    private boolean canEditSettings = false;

    /** Allows members of the role to view and audit conversations conducted with this chatbot. */
    @Column(name = "can_audit_chats", nullable = false)
    private boolean canAuditChats = false;

    public ChatbotRoleGrant(Role role,
                            ChatBot chatBot,
                            boolean canManageRag,
                            boolean canEditSettings,
                            boolean canAuditChats) {
        this.role = role;
        this.chatBot = chatBot;
        this.canManageRag = canManageRag;
        this.canEditSettings = canEditSettings;
        this.canAuditChats = canAuditChats;
    }

    /** Returns true when at least one management capability is enabled on this grant. */
    @Transient
    public boolean hasAnyCapability() {
        return canManageRag || canEditSettings || canAuditChats;
    }
}
