package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents a chatbot instance tied to a specific department.
 * Each chatbot can use the global LLM configuration or override it with a
 * dedicated endpoint (OpenAI-compatible or Ollama).
 */
@Entity
@Table(name = "chatbots")
@Data
@NoArgsConstructor
public class ChatBot {

    /**
     * Determines which LLM backend this chatbot uses.
     * GLOBAL      – reads credentials from application.properties (default)
     * OPENAI_COMPATIBLE – connects to a custom OpenAI-compatible endpoint
     * OLLAMA      – connects to a local/remote Ollama server
     */
    public enum LlmProvider {
        GLOBAL,
        OPENAI_COMPATIBLE,
        OLLAMA
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 150)
    private String name;

    @Column(length = 500)
    private String description;

    /** System prompt injected at the start of every conversation. */
    @Column(name = "system_prompt", columnDefinition = "TEXT")
    private String systemPrompt;

    /** Bootstrap Icons class shown in the UI (e.g. "bi bi-robot"). */
    @Column(name = "icon", length = 50)
    private String icon = "bi-robot";

    @Column(nullable = false)
    private boolean active = true;

    /** People may ask for access to this chatbot. Its managers decide (Flyway V13). */
    @Column(name = "registration_open", nullable = false, columnDefinition = "boolean default false")
    private boolean registrationOpen = false;

    /**
     * Optional alternate display title shown on the registration form so the real internal chatbot
     * name does not need to be exposed to applicants (Flyway V16). Falls back to {@link #name} when blank.
     */
    @Column(name = "registration_display_title", length = 150)
    private String registrationDisplayTitle;

    /** Returns the registration-safe label shown to applicants requesting access. */
    @Transient
    public String getRegistrationLabel() {
        return (registrationDisplayTitle != null && !registrationDisplayTitle.isBlank())
                ? registrationDisplayTitle.trim()
                : name;
    }

    /** Owner that manages the chatbot. Further departments with access are in {@code chatbot_departments}. */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "department_id", nullable = false)
    private Department department;

    /**
     * Metadata filter key used when querying pgVector for relevant documents.
     * Matches the "chatbot_id" field stored in vector document metadata.
     * Falls back to global / explicitly assigned documents when blank.
     */
    @Column(name = "rag_filter_key", length = 100)
    private String ragFilterKey;

    /**
     * Controls whether pgVector RAG similarity search is executed before calling the LLM.
     * Disabling RAG on general-purpose assistants eliminates embedding round-trip latency.
     */
    @Column(name = "rag_enabled", nullable = false, columnDefinition = "boolean default true")
    private boolean ragEnabled = true;

    /**
     * When true, every answer comes from documents, database reports or the user's own files. A question without
     * such evidence receives {@link #getNoAnswerMessage()} without a model call. Requires {@link #ragEnabled}.
     */
    @Column(name = "documents_only", nullable = false, columnDefinition = "boolean default false")
    private boolean documentsOnly = false;

    /** Reply when {@link #documentsOnly} finds nothing. Blank uses the default text of {@code DocumentsOnlyPolicy}. */
    @Column(name = "no_answer_message", length = 500)
    private String noAnswerMessage;

    /**
     * Controls whether reasoning/thinking mode is allowed for reasoning-capable models
     * (e.g., Qwen3, DeepSeek-R1). When false, the prompt instructs the model to answer directly
     * without extended chain-of-thought blocks.
     */
    @Column(name = "thinking_enabled", nullable = false, columnDefinition = "boolean default true")
    private boolean thinkingEnabled = true;

    /** Allow charts in model output for this assistant. */
    @Column(name = "charts_enabled", nullable = false)
    private boolean chartsEnabled = true;

    /** Allow tables in model output for this assistant. */
    @Column(name = "tables_enabled", nullable = false)
    private boolean tablesEnabled = true;

    /** Allow diagrams in model output for this assistant. */
    @Column(name = "diagrams_enabled", nullable = false)
    private boolean diagramsEnabled = true;

    // ── Per-chatbot LLM overrides (only used when llmProvider != GLOBAL) ──

    @Enumerated(EnumType.STRING)
    @Column(name = "llm_provider", nullable = false, length = 30)
    private LlmProvider llmProvider = LlmProvider.GLOBAL;

    /** Base URL of the custom LLM endpoint (e.g. http://host/v1). */
    @Column(name = "llm_base_url", length = 500)
    private String llmBaseUrl;

    /**
     * API key for the custom endpoint.
     * Supports plain keys (sent as "Bearer <key>") and prefixed keys
     * such as "apikey <key>" used by some providers.
     */
    @Column(name = "llm_api_key", length = 2000)
    private String llmApiKey;

    /** Model name to pass in the "model" field of each chat request. */
    @Column(name = "llm_model", length = 200)
    private String llmModel;

    /**
     * Optional per-chatbot maximum output tokens ({@code max_completion_tokens} / {@code num_predict}).
     * When {@code null} or {@code <= 0}, omitted from custom OpenAI-compatible/vLLM requests so the
     * inference server dynamically uses the remaining {@code max_model_len} window without HTTP 400 errors.
     */
    @Column(name = "llm_max_tokens")
    private Integer llmMaxTokens;

    /** Context window of this chatbot's model in tokens. {@code null} uses the global setting of the provider. */
    @Column(name = "llm_context_tokens")
    private Integer llmContextTokens;

    /** Optional per-chatbot sampling temperature ({@code 0.0 .. 2.0}); {@code null} keeps model/server default. */
    @Column(name = "llm_temperature")
    private Double llmTemperature;

    /** Optional per-chatbot nucleus sampling {@code top_p} ({@code 0.0 .. 1.0}); {@code null} keeps default. */
    @Column(name = "llm_top_p")
    private Double llmTopP;

    /** Optional OpenAI-compatible/vLLM {@code frequency_penalty} ({@code -2.0 .. 2.0}); {@code null} keeps default. */
    @Column(name = "llm_frequency_penalty")
    private Double llmFrequencyPenalty;

    /** Optional OpenAI-compatible/vLLM {@code presence_penalty} ({@code -2.0 .. 2.0}); {@code null} keeps default. */
    @Column(name = "llm_presence_penalty")
    private Double llmPresencePenalty;

    // ── Isolated public unauthenticated access settings (ROLE_ADMIN only) ──

    /**
     * When true, exposes this chatbot on the isolated {@code /public/chat/{publicSlug}} endpoint
     * without requiring login. Strictly limited to {@code SCOPED} documents assigned to this bot
     * (never {@code GLOBAL} organizational documents, database reports, or private attachments).
     */
    @Column(name = "public_access", nullable = false, columnDefinition = "boolean default false")
    private boolean publicAccess = false;

    /** Unique URL-safe slug ({@code [a-z0-9-]+}) used at {@code /public/chat/{publicSlug}}. */
    @Column(name = "public_slug", length = 80)
    private String publicSlug;

    /** Whether sanitized document source titles may be displayed beneath public replies. */
    @Column(name = "public_show_sources", nullable = false, columnDefinition = "boolean default false")
    private boolean publicShowSources = false;

    /** Optional per-bot override for max tokens per anonymous session ({@code null} = global public default). */
    @Column(name = "public_session_token_limit")
    private Long publicSessionTokenLimit;

    /** Optional per-bot override for max daily tokens across all anonymous visitors ({@code null} = global default). */
    @Column(name = "public_daily_token_limit")
    private Long publicDailyTokenLimit;

    /** Optional per-bot override for max input message length in characters ({@code null} = global default). */
    @Column(name = "public_max_message_chars")
    private Integer publicMaxMessageChars;
}
