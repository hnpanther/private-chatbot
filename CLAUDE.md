# CLAUDE.md — Private Chatbot Project

> **AI Agent Notice:** Always read both this file and [AGENTS.md](./AGENTS.md) before modifying the codebase during AI-assisted / vibe-coding development.

## Mandatory Engineering Standards (Non-Negotiable)

1. **100% Offline / Air-Gapped Ready:** The application MUST work in completely offline environments with zero internet access. All UI frameworks, icons, stylesheets, scripts, fonts, and dependencies must be bundled inside the application (Maven WebJars or `src/main/resources/static/**`). **Never** use external CDNs, Google Fonts, or remote assets.
2. **Clean Code, Standard Structure & Thorough Commenting:** Follow clean-code best practices and standard Spring Boot layered architecture (`config`, `controller`, `service`, `repository`, `entity`, `dto`, `util`). Write transparent, easily extensible code and add clear comments/Javadocs across all classes, methods, templates, stylesheets, and scripts.
3. **Strictly English Documentation & Comments:** All `.md` documentation files, Javadocs, inline comments (Java, HTML, CSS, JS, properties, XML), and log messages MUST be written strictly in **English**. (Only end-user UI copy inside Thymeleaf views is in Persian/RTL.)

## Project Summary

A private, multi-department chatbot web application built with Spring Boot 4.2.0 and Spring AI 2.1.0.
Users see only the chatbots assigned to their department. Admins can manage users, departments, and chatbots.
Each chatbot can connect to a global OpenAI-compatible endpoint, its own custom endpoint, or an Ollama instance.

## Tech Stack

| Layer         | Technology                                      |
|---------------|-------------------------------------------------|
| Backend       | Spring Boot 4.2.0, Java 25, Lombok 1.18.48      |
| AI            | Spring AI 2.1.0 (openai-java-core SDK)          |
| DB            | PostgreSQL (Docker: pgvector/pgvector:pg18-trixie) |
| Vector store  | pgVector via Spring AI PgVectorStore            |
| Extraction    | Two-lane Apache Tika 4.1 over HTTP (`tika-text:9998`, `tika-ocr:9999` Persian/English OCR) + direct UTF-8 reader |
| File storage  | Local disk storage under `./data` (`app.storage.data-dir`, git-ignored, traversal-hardened) |
| Security      | Spring Security 7 + Spring Security LDAP (Active Directory / LDAPS + Brute-Force Lockout + `ROLE_DEPT_ADMIN`) |
| Frontend      | Thymeleaf 3.1 + Bespoke 100% Offline Enterprise RTL Design System (`/css/style.css`, `/js/app.js`, SSE `ReadableStream`) |
| Icons         | Bootstrap Icons 1.13.2 (WebJar)                 |
| LLM backends  | OpenAI-compatible APIs, Ollama                  |
| Tests         | JUnit 5, Mockito, H2 (in-memory for repo tests) |

## Key Architecture Decisions

### Circular Dependency Fix
`PasswordEncoder` is defined in `AppConfig`, NOT `SecurityConfig`.
Without this, `SecurityConfig → UserService → PasswordEncoder → SecurityConfig` causes a circular bean error.

### Spring Security 7 — Active Directory, Local Auth & Brute-Force Lockout
Authentication mirrors the `file-management` enterprise security architecture:
- **Provider Order:** When `app.auth.ldap.activedirectory.enabled=true` (`AD_ENABLED=true`), `ActiveDirectoryCustomAuthenticationProvider` runs first and `DaoAuthenticationProvider(userService)` runs second.
- **Graceful AD Outage Fallback:** An unreachable AD server is translated from `InternalAuthenticationServiceException` into `AuthenticationServiceException` so `ProviderManager` still falls through to `DaoAuthenticationProvider`, ensuring local accounts (e.g. `admin`) are never locked out during AD outages.
- **Per-User `loginType` Gate (`users.login_type`):**
  - `0` (`LOGIN_TYPE_ANY`): account may authenticate via either Active Directory or local BCrypt password.
  - `1` (`LOGIN_TYPE_LOCAL_ONLY`): local database password only (AD rejects with `BadCredentialsException` so `DaoAuthenticationProvider` handles it).
  - `2` (`LOGIN_TYPE_AD_ONLY`): Active Directory only (`UserService.loadUserByUsername` rejects local sign-in with `UsernameNotFoundException`).
- **LDAPS Truststore & Multi-Controller Failover:** `url` accepts multiple space- or comma-separated controllers (`ldaps://dc01:636 ldaps://dc02:636`). `LdapTrustStoreSocketFactory` pins self-signed DC or private CA certificates from a PKCS12/JKS file without altering JVM `cacerts`. Setting `verify-hostname=false` requires a truststore pin.
- **Brute-Force Lockout:** `LockoutAuthenticationManager` + `LoginAttempts` lock a username for `lock-minutes` (default 15) after `max-failed-attempts` (default 5) consecutive wrong passwords and redirect to `/login?locked=true`. Admins can unlock locked users early from `/admin/users`.

### OTP Webhook Sign-In (Flyway V9)
- `User.mobile` (unique normalized index `uq_users_mobile`) and `User.otpMode` (`NONE`, `SECOND_STEP`, `ONLY`) are enforced both in `UserService` and in `/admin/users`. Active Directory-only users (`loginType=2`) cannot select `ONLY`.
- `OtpService` issues HMAC-hashed challenges in `otp_challenges` with expiry, resend cooldown, max-attempt lockout, and session ID rotation after verification.
- `OtpSecretCrypto` encrypts the webhook secret at rest with AES-256-GCM (`APP_OTP_ENCRYPTION_KEY`).
- Mobile-only sign-in answers identically for known and unknown numbers in every step (`requestMobileOnlyLogin`, `resendMobileOnly`, `verify` with `mobileOnly`). Log the reason instead of returning it. Codes are issued in the background to keep the response time equal.
- `SlidingWindow` limits requests per IP address here and in `PublicChatService`, with a fixed maximum of addresses.
- `OtpWebhookClient` signs webhook POST payloads with `HMAC-SHA256` (`X-OTP-Signature`) and enforces SSRF checks (blocks embedded URL credentials, `0.0.0.0`, `::`, and link-local `169.254.0.0/16`).
- Independent fail-closed admin setting `otp.webhook.mobile-login-enabled` (default `false`): when disabled, `/login` hides the mobile sign-in tab and `OtpLoginController` rejects mobile-only `/login/otp/request`, `/login/otp/verify`, and `/login/otp/resend` requests server-side.

### Isolated Public Unauthenticated Chatbots (Flyway V10)
- Gated by deployment-level fail-closed property `app.public-chat.enabled` (`PUBLIC_CHAT_ENABLED=false` default). When `false`, public routes return `404` and admin UI/service reject enabling public access.
- `PublicChatController` (`/public/chat/{slug}`) and `PublicChatApiController` (`/api/public/chat/{slug}/...`) serve isolated anonymous sessions backed by `PublicChatService`, `PublicChatRateLimiter`, and `public_chat_usage`.
- **Strict RAG isolation:** Public chatbots only search `SCOPED` documents explicitly assigned to that chatbot in both `ScopedVectorSearch` and `LlmService`; `GLOBAL` documents are never exposed to public sessions.
- Enforces non-resettable per-session token caps, per-bot and global daily token budgets, per-IP hourly rate limits, and a dedicated public concurrency cap.

### OWASP Security Controls
- **Offline Numeric CAPTCHA:** `CaptchaService` + `CaptchaController` (`GET /captcha/image`) render a 100% offline, pure-JDK geometric-stroke 5-digit PNG challenge (zero OS font or internet dependencies) with single-use session verification, 5-minute TTL, and Persian/Arabic digit normalization. Enforced on `POST /login` (`CaptchaLoginFilter` before authentication so invalid CAPTCHAs do not count toward lockout), `POST /login/otp/request` (`AuthController`), and `POST /register` (`RegistrationController`). Controlled via `app.captcha.enabled` (`CAPTCHA_ENABLED=true` default).
- **CSRF:** Enforced on all browser forms and all authenticated `/api/chat/**` routes. Only `/api/v1/external/**` (API-key authenticated) and `/api/public/chat/**` (unauthenticated public bots) are exempt in `SecurityConfig`.
- **Headers & Cookies:** `SecurityConfig` sets `Content-Security-Policy`, `Permissions-Policy`, `X-Content-Type-Options: nosniff`, `Referrer-Policy`, and `X-Frame-Options: DENY`. `application.properties` enforces `HttpOnly`, `SameSite=Lax`, cookie-only session tracking, configurable `SESSION_COOKIE_SECURE`, and suppresses error stack traces/messages.

### Access to a Chatbot, Excel Import & Ticketing (Flyway V13, V15, V16, V17)
`ChatbotAccessService` is the only place that decides who may use, manage or review a chatbot. Access comes from the owning department tree, from `chatbot_departments` (use only, never management; defaults to `all_documents = TRUE` with optional category/document limits in V17), from `chatbot_role_limits` (`grants_access = TRUE` in V17; defaults to `all_documents = TRUE` with optional category/document limits), or from `chatbot_members` (`access_enabled = TRUE`; setting `access_enabled = FALSE` explicitly blocks a user even if their department or role group grants access). `chatbot_managers` gives `BOT_MANAGER` and RAG rights for that chatbot, projected by `ChatbotDelegationService`, without a permission of its own.
- `allowedDocuments(user, bot)` returns `null` for unlimited access (`ROLE_ADMIN`, `ADMIN_ALL_DEPARTMENTS`, explicit chatbot managers, and owning department managers are never restricted), or the resolved set of document IDs combining: document-level `restricted_audience` (`document_allowed_roles` / `document_allowed_users`), per-user allowlists (`chatbot_members` + categories + `chatbot_member_documents`), per-role-group allowlists (`chatbot_role_limits` + categories + `chatbot_role_documents`), and per-department allowlists (`chatbot_departments` + `chatbot_department_categories` + `chatbot_department_documents`). Pass it to every retrieval path: `LlmService.retrieveRag`, `ScopedVectorSearch.search` and `CatalogRetrieval.Scope`. An empty set means no document. A new query that feeds an answer must apply it.
- `/admin/access` provides a 4-tab unified access console (Requests, Users, Role Groups, Departments) backed by `GET /admin/access/scope-options?chatbotId=<id>`, which returns ONLY the categories (with document counts) and documents belonging to the selected chatbot so admins never sift through unrelated files.
- Precedence in `allowedDocuments`: the row of the person, then a group with all documents, then the union of limited groups and departments. A restricted audience applies to every case. Public chatbots use `publicDocuments`, which leaves restricted documents out. `KnowledgeDocument.restrictedAudience` is written only by `replaceDocumentAudience` (the column is not updatable through JPA).
- Blocking a person (`blockMember`) keeps the document limit, and `changeLimit` never unblocks.
- `managedChatBots` lists only named managers, because `ChatbotDelegationService` turns it into document rights. Use `reviewableChatBots` for access management and `ticketChatBots` for tickets.
- `Permission` covers every feature/endpoint (33 constants, synchronized with `role_permissions_known` in V16 and guarded by `EnterpriseRbacRegistrationTicketsAndDocAclTest`).
- `UserExcelImportService` provides offline `.xlsx` template download (`/admin/users/import-template`) and bulk user import (`/admin/users/import`) enforcing email/mobile uniqueness and caller privilege hierarchy. `GET /admin/users/import` is the page for groups with `ADMIN_IMPORT_USERS` but without the account list.
- Self-registration (`/register`, `/account/access`) displays `ChatBot.registrationDisplayTitle` (hiding internal bot names), requires valid unique `email`, normalized `mobile` (used as default username on approval), and an explanatory `note`.
- `SupportTicketService` / `TicketController` (`/tickets`) / `TicketAdminController` (`/admin/tickets`) provide end-user support ticketing scoped to admins and owning department/chatbot managers.
- A document that is neither in a permitted category nor chosen individually, and a passage without `document_id`, is never shown to a limited member.
- `findPeople` shows a chatbot manager only accounts of the own and the chatbot's departments, and never a mobile number.
- `AccessRequestService` answers identically for a repeated pending request, but tells a person whose mobile number already has an account to sign in. The limit per IP address is checked first, so numbers cannot be tested in bulk. `app.registration.enabled` is checked in every method, and the public form also needs mobile sign-in by OTP. Approval of a public request creates the account with `OtpMode.ONLY` and is refused when the number has an account by now. The request of a signed-in person only adds the chatbot.
- `ChatbotAccessRepository` uses JDBC. `RecordUsage` checks its tables.

### Confirmation Dialogs
A form that asks a question itself checks `form.dataset.pcbConfirmed` and sends with `PcbUI.submitConfirmed(form, submitter)`. Never delete the mark in a listener, because the listeners after it would ask again.

### Security Rules From the Review of 2026-12-27
- `OutboundAddress` validates the address of every chatbot model server and webhook. The global key is sent only to the global address.
- `UserService` methods for account changes take the acting user. Only a full administrator changes administrators, groups and accounts with more rights than the actor.
- Files are deleted with `AfterCommit`, never inside the transaction.
- `ExternalVectorIngestionService.RESERVED_METADATA` lists the keys an API client cannot set. Add every new metadata key that decides access.
- A document open to every chatbot is changed only by a full administrator.
- `regenerate` keeps the earlier reply until a new one is stored.
- Entity relations are excluded from `toString` and `equals`. `ChatBot` and `Department` forms bind only the fields allowed by `AdminController.bindOnlyOwnFields`.

### Account Changes During a Session
Every request reads the account again (`CurrentAccessFilter`). A disabled or deleted account, a new password and a changed sign-in method end the session with the next request, and changed groups apply without a new sign-in. An answer that is already being written is still finished. Keep the ASYNC branch of the filter: a stream is authorized again when it ends, and must see the permissions of its start.

`AccountController` changes the own password and renews the principal in the current session, so only the other sessions end. `BrandModelAdvice` sets `canChangePassword` for the menu.

### Error Pages
`templates/error.html` serves every browser error. Keep it free of database access, the navbar fragment and exception text. A page controller answers a missing record with `sendError(404)` instead of an uncaught `IllegalArgumentException`.

### Spring AI 2.0 — OpenAI Client
`OpenAiApi` class was removed. Use `OpenAIClientImpl(ClientOptions)` from `com.openai.client`.
`ClientOptions.builder()` requires an explicit `httpClient` — use `SpringAiOpenAiHttpClient.builder().build()`.
Both sync AND async clients must be provided to `OpenAiChatModel.builder()`:
```java
OpenAIClientImpl impl = new OpenAIClientImpl(clientOptions);
OpenAiChatModel.builder()
    .openAiClient(impl)
    .openAiClientAsync(impl.async())   // ← required — prevents OpenAiSetup from running
    ...
```
Same pattern is used in `AppConfig.embeddingModel()` with `OpenAiEmbeddingModel.builder()`.

### Spring AI 2.0 — Ollama
`OllamaOptions` renamed to `OllamaChatOptions`.
Builder method `.defaultOptions()` renamed to `.options()`.

### Spring AI 2.0 — Property Names
Old (deprecated): `spring.ai.openai.chat.options.model`
New (correct):    `spring.ai.openai.chat.model`
Same pattern for `temperature`, `max-completion-tokens`, `embedding.model`.

### Thymeleaf 3.1 — Security Restriction
String variables are blocked in `th:onclick` expressions, and the content security policy blocks every inline handler.
Fix: put values in `th:data-*` attributes and name the handler with `data-click`, `data-change`, `data-input` or `data-submit`.

### Content Security Policy
`SecurityConfig.CONTENT_SECURITY_POLICY` is enforced on every response, with `script-src 'self'` and no `unsafe-inline` for scripts. A page therefore cannot contain a script body or an `on*` attribute, and the browser ignores such code without a visible error.
- Page code lives in `static/js/pages/<page>.js`. It registers its handlers with `window.PcbUI.actions({ name })`, and markup refers to them as `data-click="name"`. Handlers receive `(element, event)`. This also covers markup added later through `innerHTML`.
- A form that needs confirmation carries the question in `data-confirm-submit`.
- Server values reach scripts through `data-*` attributes or the JSON block `#chatConfig` in `chat/index.html`.
- Inline `style` attributes are still allowed.
- Mermaid runs in `/js/diagram-frame.html`, a sandboxed page with the stricter `DIAGRAM_FRAME_POLICY`. It is the only page that may be framed, and only by this application.
- `ContentSecurityPolicyTest` fails when a template or script contains inline code or uses an unregistered action.

### AppConfig — Three Beans
`AppConfig` provides three beans:
1. `PasswordEncoder` — BCrypt, avoids circular dependency
2. `ChatClient` — wraps the auto-configured `OpenAiChatModel`, explicitly typed to avoid Ollama ambiguity
3. `EmbeddingModel` (`@Primary`) — branches on `AI_EMBEDDING_PROVIDER`:
   - `OPENAI_COMPATIBLE` (default): `OpenAiEmbeddingModel` with apikey interceptor + separate base URL support
   - `OLLAMA`: `OllamaEmbeddingModel` using `AI_EMBEDDING_BASE_URL` (falls back to `OLLAMA_BASE_URL`)

### Per-Chatbot LLM Client Cache
`LlmService` holds a `ConcurrentHashMap<Long, ChatClient>`.
Cache is invalidated via `evictCache(id)` whenever an admin saves or deletes a chatbot.
GLOBAL provider chatbots reuse the shared `defaultChatClient` bean from `AppConfig`.
`ChatClient` is stateless — sharing one instance across all concurrent users is safe.

### Authorization Header — non-Bearer APIs
Some OpenAI-compatible APIs use `Authorization: apikey <key>` instead of `Bearer`.
Store the full prefixed value in the `llmApiKey` field: e.g. `apikey 283de96a-...`.
The OkHttp interceptor in `LlmService.buildOpenAiClient()` detects the prefix and sets the header correctly.
Same logic applies to the embedding client in `AppConfig.embeddingModel()`.

`LlmEndpoint.authorization` holds this rule for all clients. The global chat client is auto-configured by Spring AI, so `AppConfig.openAiHttpClient()` sets the header with an interceptor. `LlmEndpoint.ollamaBaseUrl` removes a trailing `/v1` or `/api`.

### Model Options and Context Window
`LlmService.contextTokensFor` uses `ChatBot.llmContextTokens` (Flyway V8) first, then `AI_CONTEXT_TOKENS` or `OLLAMA_CONTEXT_TOKENS`. Never cap it with the global value elsewhere. `LlmService.retryFor` decides whether a refused request is repeated once: with a smaller output limit, or without `think` for an Ollama model that does not support it.

### Bean Ambiguity (OpenAI vs Ollama)
Ollama auto-configurations (both chat AND embedding) are excluded in `application.properties`:
```
spring.autoconfigure.exclude=org.springframework.ai.model.ollama.autoconfigure.OllamaChatAutoConfiguration,\
  org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingAutoConfiguration
```
`AppConfig.chatClient()` explicitly takes `OpenAiChatModel` (not `ChatModel`) to avoid ambiguity.

### RAG — Scoped Retrieval, Structured Chunking, Context Headers & Neighbor Expansion
- **SQL Scope Pushdown (`ScopedVectorSearch`, Phase R1.1):** On PostgreSQL, `ScopedVectorSearch` embeds the query once and pushes `GLOBAL` / `SCOPED` (`assigned_chatbot_ids` and `chatbot_id` tag overlap) predicates directly into the `vector_store` SQL `WHERE` clause before `ORDER BY embedding <=> ?::vector LIMIT ?`, preventing chunks assigned to other chatbots from crowding out semantic hits. `LlmService.isDocumentVisibleToChatBot` remains in place as defense in depth.
- **Structure-Aware Chunking (`StructureDetector` + `SmartTextChunker.chunkSections`, Phase R1.2):** Prose documents default to `app.rag.chunking=STRUCTURED` (`app.rag.chunk-size=1800`, `app.rag.chunk-max-size=2600`, `app.rag.chunk-overlap=200`), keeping Persian/Latin clauses, chapters, and standard IMS procedure sections intact while recording `section_path` breadcrumbs and page ranges (`page` .. `page_end`). Set `RAG_CHUNKING=FIXED` for fixed-window slicing. Full administrators can queue low-priority background re-chunking across existing files via `POST /admin/documents/reindex-all`. Department managers cannot reindex.
- **Contextual Chunk Headers (Phase R1.3):** Non-tabular chunks prepend a one-line `[<type> <number> | <subject> | <section_path>]` header extracted before embedding and store it in `metadata.context_header` so citation previews strip it cleanly. Spreadsheet chunks remain untouched.
- **Same-Section Neighbor Expansion (Phase R1.4):** After merging lexical and semantic hits, `LlmService` loads adjacent chunks (`chunk_index +/- app.rag.neighbor-window`, default `1`, indexed by Flyway `V2`) sharing the same `document_id` and non-empty `section_path`, bounded by `PromptBudget.room(...)`.
- **Strict Grounding Rules (Phase R1.5):** Evidence instructions require inline `[source | location]` citations, single-sentence abstention when evidence is absent, numbered checklists for requirements/steps, verbatim amounts/dates, and strict separation of figures across distinct documents unless a comparison was requested.
- **Offline Evaluation Runner (`RagEvaluationRunnerTest`, Phase R0.1):** Golden question fixtures live in `src/test/resources/rag-eval/golden-questions.json`; run against a live corpus with `-Drag.eval=true` to emit CSV and Markdown `Recall@K` / `MRR` reports under `target/rag-eval/`.

- **Extraction order and page citations:** Both Tika lanes set `pdf-parser.sortByPosition=true`, because Persian PDFs often store right-to-left runs out of reading order. `SmartTextChunker` records page marks inside each section, so every slice cites only its own pages. `StructureDetector` ignores numbered table and contents rows. Changing any of these requires re-indexing.
- **No evidence:** When retrieval runs and finds nothing, `RagRetrievalResult.notFound()` adds an instruction that forbids guessing organizational facts and still allows general chat.
- **Spreadsheet rows:** `RagLookup.matchingRows` treats words found in the header as column names, keeps the closest records and passes the header separately as `sheet_header`. Long numbers next to currency, amount or date words are not identifiers.
- **Filtered vector search:** Connections set `hnsw.iterative_scan=strict_order` (pgvector 0.8+), so scope filters do not empty the result of an HNSW scan.
- **Prompt window:** `LlmService.contextTokensFor` is the single source for the model window. The oldest history turns are dropped before evidence or instructions.

### Document catalog

CatalogQuery routes Persian inventory, count, number, comparison and document-specific requests before ordinary retrieval. DocumentCatalogRepository resolves current global and explicit assignments on INDEXED files before grouping. Preserve this boundary in both SQL and vector filters, including the final membership check. CatalogExtractor shares cover rules across ingestion and recovery. V8 owns the relational metadata and V9 indexes the existing PostgreSQL document ID expression. Preserve verified edits during automatic refresh. CatalogEnricher runs only for opt-in manual refreshes against loopback. Keep citation diagnostics behind ROLE_ADMIN, including history, streaming and audit views.

**Document types (Flyway V6):** `document_types` holds the types an administrator manages, and `document_type_links` allows several per document. `document_metadata.document_type` stays the main type, which groups the files of one logical document. `CatalogExtractor.TYPES` lists only the types that extraction recognizes, so read names from `DocumentTypeService`. `CatalogQuery` recognizes added types by name, and a miss continues with ordinary retrieval.

### RAG Query Enrichment
Independent requests search only the current question. For follow-up cues, include up to three earlier user messages, stopping at the latest independent question. Visualizations of supplied sample data skip retrieval unless a source is requested. Apply `RAG_SIMILARITY_THRESHOLD` (default 0.60) only to semantic candidates. Interleave authorized PostgreSQL full-text and semantic matches by rank and deduplicate by chunk ID. Identifier lookups in the current turn use exact matching only. `vector_store.search_text` and `numbers` are generated columns (Flyway V14). Never fold the content inside a query again: it costs about 1 ms per passage and exceeded the 5 s limit. A changed folding rule needs a migration and the same change in `RagLookup.fold`.

Store retrieval methods with each citation. Only `ROLE_ADMIN` may receive method metadata. Use `ChatService.visibleCitations` when returning chat citations and enforce the administrator role separately on audit pages.

**Hidden sources:** Without `CHAT_VIEW_CITATIONS`, neither the user nor the model receives a file name, location or report name. `ChatService.openEvidence` applies `RagRetrievalResult.withoutSources()`, which depends on the passage header written by `LlmService`, and `ReportAnswerService` leaves the title out itself. Catalog titles come from file names, so `CatalogRetrieval` and `CatalogExtractor.withoutTitle` prepare a second version in `RagRetrievalResult.concealed`. Only a document list may show a title to this user, and only a verified one. Citations are still stored for the audit pages. A new kind of evidence must follow the same rule.

**Only from documents (Flyway V11):** `ChatBot.documentsOnly` is applied by `DocumentsOnlyPolicy` in `ChatService.openEvidence` and `PublicChatService.prepareTurn`. Without evidence the application answers itself and the model is not called. A new source of evidence must be recognized in `DocumentsOnlyPolicy.enforce`.

**Document validity (Flyway V11):** `KnowledgeDocument.validity` is copied to `metadata.validity` of the chunks. `SUPERSEDED` is used only when `DocumentHistory` recognizes a question about earlier revisions, and `DRAFT` never. Every query over `vector_store` or the catalog that feeds an answer needs this rule next to the scope and `enabled` rules. `DocumentValidityService` compares revisions after each committed `CatalogChanged` event, so publish that event after any change of files, scope or catalog data. It never touches rows with `validity_locked`. `ControlledDocument` holds the code and revision patterns.

**Whole documents:** `WholeDocumentReader` replaces the passages of a summary or checklist question when one document was identified. It uses `LlmService.ask` for each part and `RagRetrievalResult.appendix` for the notice about unread parts. `readChars` counts the reading for the quota. The stream sends `status` events and stops the reading when the client leaves.

### Network Calls and Transactions
No transaction may be open while a model, embedding server, webhook or file service answers. `ScopedVectorSearch.search` therefore has no `@Transactional`, and `OtpAuthService` commits the challenge, calls the webhook and cancels the challenge in a second transaction on failure. `DB_POOL_SIZE` must stay above `app.llm.max-concurrent-requests`.

### Model Keys
`ModelKeyCipher` encrypts `ChatBot.llmApiKey` in `AdminService.saveChatBot` and decrypts it only in `LlmService.buildOpenAiClient`. An unreadable key must fail there. Never fall back to the global key, because it would be sent to the address of that chatbot.

### Offline Deployment
All HTML templates use WebJar paths (`/webjars/**`) — no CDN dependencies.
Bootstrap RTL and Bootstrap Icons are bundled via Maven WebJars served automatically by Spring Boot.
Font stack: `'Vazirmatn', Tahoma, 'Segoe UI', Arial, sans-serif` (no Google Fonts).

### Bootstrap RTL — justify-content Direction
In Bootstrap RTL (with `dir="rtl"`), the visual meaning of classes is **reversed**:
- `justify-content-start` = visually **RIGHT** (RTL start = right edge)
- `justify-content-end` = visually **LEFT** (RTL end = left edge)

Chat message layout (as implemented):
- User messages: `justify-content-end` → LEFT side (user avatar on leftmost, then bubble)
- AI messages: `justify-content-start` → RIGHT side (bubble, then AI avatar on rightmost)

### Phone Layout
Section 12 of `style.css` holds the phone and touch rules. Below 700px every `.pcb-table` row becomes a card, and `labelTableCells()` in `app.js` copies the column titles into `data-label`, so a new admin table needs only the `pcb-table` class and a `thead`. Keep touch controls at 2.6rem or larger and form text at 16px, because iOS zooms into smaller fields. On touch devices Enter starts a new line in the composer and the send button submits.

### ShamsiDateUtil
`@Component("shamsi")` at `util/ShamsiDateUtil.java`. Converts `LocalDateTime` to Jalali (Shamsi) calendar
with Persian digits. Used in templates as `${@shamsi.format(date)}` and `${@shamsi.formatTime(date)}`.

### Session Delete
Chat sessions can be deleted from the UI (trash icon in session sidebar, visible on hover).
`DELETE /api/chat/session/{id}` — ownership-checked, cascades to messages via JPA.

### Deleting Records in Use
`RecordUsage` refuses to delete a user, chatbot, department or custom group that other data refers to, and names that data. Never delete or detach related data as a side effect. A new table that refers to one of these records needs a check there. The foreign keys remain the last protection, so do not add `ON DELETE CASCADE` to them.

### Chat History Window
`ChatService.sendMessage()` fetches the last `historyLimit` (default 20) messages (newest first),
reverses them, and drops the just-saved user message to avoid duplication before passing to LLM.
RAG uses up to **3 earlier user messages** for follow-ups (separate from the full history window).

## File Map

```
src/main/java/com/hnp/privatechatbot/
├── PrivateChatbotApplication.java
├── config/
│   ├── AppConfig.java          — PasswordEncoder + ChatClient + EmbeddingModel (custom, apikey interceptor)
│   ├── SecurityConfig.java     — Spring Security filter chain (CSRF enforced on forms & /api/chat/**; exempt only for /api/v1/external/** and /api/public/chat/**)
│   └── DataInitializer.java    — seeds ROLE_ADMIN, ROLE_USER, ROLE_DEPT_ADMIN + default admin user
├── entity/
│   ├── User.java               — username, password (BCrypt), fullName, email, enabled, createdAt, roles, departments
│   ├── Role.java               — name (e.g. "ROLE_ADMIN"), description
│   ├── Department.java         — name, nameEn, description, active; one-to-many chatBots
│   ├── ChatBot.java            — name, description, systemPrompt, icon (Bootstrap Icons class e.g. "bi-robot"),
│   │                             active, department, ragFilterKey, llmProvider (GLOBAL/OPENAI_COMPATIBLE/OLLAMA),
│   │                             llmBaseUrl, llmApiKey, llmModel
│   ├── ChatSession.java        — title (first 60 chars of first message), user, chatBot,
│   │                             createdAt, updatedAt (@PreUpdate auto-set), messages (cascade ALL)
│   └── ChatMessage.java        — role (USER/ASSISTANT/SYSTEM), content, createdAt,
│                                 inputTokens, outputTokens (null — reserved for future analytics)
├── report/                     — Approved reports from one external database: ReportDbProperties, ReportDatabase,
│                                 ReportSql, ReportValues, ReportPlanner, ReportAccess, ReportRunner, ReportAnswerService
├── repository/
│   ├── ChatBotRepository.java  — findByActiveTrueOrderByDepartmentNameAsc, findByDepartmentsAndActiveTrue (JPQL)
│   ├── ChatSessionRepository.java — findByUserAndChatBotOrderByUpdatedAtDesc, findByIdAndUser, findByChatBot
│   ├── ChatMessageRepository.java — findBySessionOrderByCreatedAtAsc, findLastNBySession (JPQL LIMIT)
│   ├── UserRepository.java
│   ├── RoleRepository.java
│   └── DepartmentRepository.java
├── dto/
│   ├── ChatRequest.java        — chatbotId, sessionId (nullable = new session), message
│   ├── ChatResponse.java       — sessionId, sessionTitle, answer, success, errorMessage
│   └── UserCreateRequest.java  — username, password, fullName, email, roleIds, departmentIds
├── service/
│   ├── UserService.java        — UserDetailsService + CRUD: createUser, updateUser, toggleUserEnabled, findAll
│   ├── AdminService.java       — department/chatbot CRUD + toggleChatBotActive + getDashboardStats (5 counters)
│   ├── ChatService.java        — getAccessibleChatBots (admin=all, user=dept-filtered), session CRUD,
│   │                             sendMessage (verify access → persist user msg → build history →
│   │                             call LLM → persist assistant msg → update title)
│   └── LlmService.java         — per-chatbot ChatClient factory + ConcurrentHashMap cache +
│                                 RAG two-mode retrieval + buildRagQuery (last 3 user msgs)
└── util/
    └── ShamsiDateUtil.java     — @Component("shamsi"), Gregorian→Jalali + Persian digits

src/main/resources/
├── application.properties
├── logback-spring.xml          — file + console logging, daily rotation, 90 days / 2 GB retention
├── static/
│   ├── css/style.css           — Light/Dark RTL design system, chat layout, code blocks, drawers
│   └── js/app.js               — Offline theme manager, XSS-safe Markdown/<think> renderer, table search
└── templates/
    ├── fragments/navbar.html
    ├── auth/login.html
    ├── chat/index.html         — three-panel: chatbot list | session sidebar (+ delete btn) | messages + input
    └── admin/
        ├── dashboard.html
        ├── users.html
        ├── departments.html
        └── chatbots.html

src/test/java/com/hnp/privatechatbot/
├── PrivateChatbotApplicationTests.java
├── service/
│   ├── LlmServiceTest.java     — 14 unit tests: cache eviction, RAG modes 1&2, array/string metadata format,
│   │                             query enrichment, vectorStore exception degradation
│   └── AdminServiceTest.java   — department/chatbot CRUD, refused deletion of used records, toggle, dashboard stats
└── repository/
    └── ChatSessionRepositoryTest.java  — @SpringBootTest + H2, ownership queries, findByChatBot
```

## Environment Variables

| Variable               | Default                                          | Description |
|------------------------|--------------------------------------------------|-------------|
| `DB_URL`               | `jdbc:postgresql://localhost:5432/chatbot_db`    | PostgreSQL JDBC URL |
| `DB_USERNAME`          | `postgres`                                       | DB username |
| `DB_PASSWORD`          | `postgres`                                       | DB password |
| `DB_POOL_SIZE` | `24` | Database connections per instance. Keep it above the limit of simultaneous model requests (16) |
| `DB_CONNECTION_TIMEOUT_MS` | `10000` | Longest wait for a free database connection |
| `LLM_MAX_CONCURRENT_PER_USER` | `4` | Answers that one account may run at the same time |
| `LLM_ALLOWED_HOSTS` | *(empty)* | Hosts that a chatbot may use as its own model server, separated by commas. Empty allows every host |
| `EXTERNAL_RAG_API_ENABLED` | `false` | Opens `/api/v1/external`. When `false` it answers 404 and no API key can be created |
| `REGISTRATION_ENABLED` | `false` | Opens `/register` and `/account/access`. When `false` both answer 404 |
| `REGISTRATION_REQUESTS_PER_HOUR` | `10` | Access requests from one IP address in an hour |
| `REGISTRATION_MAX_PENDING` | `500` | No new access request is accepted while this many wait |
| `APP_TIME_ZONE` | `Asia/Tehran` | Zone of all stored and displayed times. Set it as an environment variable |
| `APP_LOG_LEVEL` | `INFO` | Log level of the application packages |
| `THYMELEAF_CACHE` | `true` | `false` reloads templates on every request, for development |
| `SCHEDULER_POOL_SIZE` | `4` | Threads for scheduled jobs |
| `AI_BASE_URL`          | `http://localhost:8001`                          | **Global chat API base URL. Must end with `/v1`.** SDK appends `/chat/completions` automatically. |
| `AI_API_KEY`           | `changeme`                                       | Global chat API key. Use `apikey <key>` only if required by the OpenAI-compatible API. |
| `AI_CHAT_MODEL`        | *(none — must set)*                              | Chat model name as returned by the provider |
| `AI_MAX_TOKENS`        | `3000`                                           | Max completion tokens per response |
| `AI_TEMPERATURE`       | `0.2`                                            | Sampling temperature (0=deterministic, 1=creative) |
| `AI_CONTEXT_TOKENS`    | `64000`                                          | Context window of the OpenAI-compatible chat models. Must not exceed the real limit. A chatbot can have its own value |
| `AI_EMBEDDING_PROVIDER`| `OPENAI_COMPATIBLE`                              | Embedding backend: `OPENAI_COMPATIBLE` or `OLLAMA` |
| `AI_EMBEDDING_BASE_URL`| *(falls back to `AI_BASE_URL` or `OLLAMA_BASE_URL`)* | Embedding API base URL. OpenAI-compatible must end with `/v1`. Ollama falls back to `OLLAMA_BASE_URL`. |
| `AI_EMBEDDING_API_KEY` | *(falls back to `AI_API_KEY`)*                   | Embedding API key (OpenAI-compatible only). Same `apikey`/`Bearer` prefix rules. |
| `AI_EMBEDDING_MODEL`   | `text-embedding-ada-002`                         | Embedding model name. For Ollama use e.g. `nomic-embed-text`. |
| `PGVECTOR_DIMENSIONS`  | `1024`                                           | **Must match the output dimension of your embedding model**, at most 2000 (HNSW limit). See "Changing the embedding model" in the README. |
| `OLLAMA_BASE_URL`      | `http://localhost:11434`                         | Global Ollama base URL (per-chatbot URL overrides this) |
| `OLLAMA_MODEL`         | `llama3`                                         | Default Ollama model |
| `OLLAMA_CONTEXT_TOKENS` | `16384` | Context window sent to Ollama as `num_ctx`. Evidence, attachments and history are budgeted against it. `0` keeps the Ollama server setting |
| `CHAT_HISTORY_LIMIT`   | `20`                                             | Max prior messages sent as LLM context per request |
| `CHAT_ARCHIVE_RETENTION_DAYS` | `30` | Days deleted conversations stay in the `ROLE_ADMIN` archive (`0` = immediate hard-delete, `-1` = keep forever, `1..3650` = nightly purge). Runtime value in `/admin/settings` takes precedence |
| `CHAT_ARCHIVE_PURGE_CRON` | `0 0 3 * * *` | Nightly cron schedule for `ChatArchiveRetentionService` in `APP_TIME_ZONE` |
| `CHAT_ATTACHMENT_RETENTION_DAYS` | `0` | Days a private chat file is kept after upload. `0` disables automatic deletion. A value saved on `/admin/attachments` takes precedence |
| `REPORT_DB_ENABLED` | `false` | Enable answers from one external report database |
| `REPORT_DB_TYPE` | `postgresql` | `postgresql`, `sqlserver`, `oracle` or `mysql`. Must match the URL |
| `REPORT_DB_URL` | *(empty)* | JDBC URL of the external database |
| `REPORT_DB_USERNAME` | *(empty)* | Account with `SELECT` on the approved views only |
| `REPORT_DB_PASSWORD` | *(empty)* | Password of that account |
| `REPORT_DB_CONNECT_TIMEOUT` | `5s` | Connection timeout |
| `REPORT_DB_QUERY_TIMEOUT` | `10s` | Time limit of one report |
| `REPORT_DB_MAX_ROWS` | `200` | Highest number of rows read from one report |
| `REPORT_DB_POOL_SIZE` | `4` | Connections to the external database |
| `RAG_TOP_K`            | `5`                                              | Maximum authorized passages after merging search results |
| `RAG_SIMILARITY_THRESHOLD` | `0.60`                                       | Minimum cosine similarity floor for semantic pgVector hits |
| `RAG_CHUNKING`         | `STRUCTURED`                                     | Prose chunking strategy: `STRUCTURED` (clause/heading-aware) or `FIXED` |
| `RAG_CHUNK_SIZE`       | `1800`                                           | Target characters per chunk |
| `RAG_CHUNK_MAX_SIZE`   | `2600`                                           | Maximum characters kept in one intact structural section before splitting |
| `RAG_CHUNK_OVERLAP`    | `200`                                            | Character overlap when splitting oversized sections |
| `RAG_NEIGHBOR_WINDOW`  | `1`                                              | Adjacent chunks (`chunk_index +/- N`) expanded within the same `section_path` (`0` disables) |
| `RAG_AUTO_SUPERSEDE` | `true` | Mark older revisions of an IMS document as superseded automatically |
| `RAG_WHOLE_DOCUMENT_MAX_CALLS` | `8` | Most model calls for reading one long document. `0` turns whole-document answers off |
| `RAG_WHOLE_DOCUMENT_SECONDS` | `180` | No further part of a long document is started after this time |
| `LOG_PATH`             | `ProdLogs`                                       | Directory for app.log and daily archives |
| `SERVER_PORT`          | `8081`                                           | HTTP server port |
| `AUTH_MAX_FAILED_ATTEMPTS` | `5`                                          | Consecutive wrong passwords per username before temporary lockout |
| `AUTH_LOCK_MINUTES`    | `15`                                             | Lockout duration in minutes (blocks sign-in even with right password) |
| `AD_ENABLED`           | `false`                                          | Enable Active Directory authentication (`app.auth.ldap.activedirectory.enabled`) |
| `AD_DOMAIN`            | *(empty)*                                        | Active Directory UPN suffix (e.g. `corp.example.com`) |
| `AD_URL`               | *(empty)*                                        | One or more LDAP/LDAPS URLs separated by spaces or commas |
| `AD_CONNECT_TIMEOUT_MS`| `5000`                                           | Per-controller connection timeout in ms before failing over to next DC |
| `AD_READ_TIMEOUT_MS`   | `10000`                                          | LDAP bind/read timeout in ms |
| `AD_TRUSTSTORE`        | *(empty — JVM default trust)*                    | Path to PKCS12/JKS truststore pinning DC or internal CA certificates |
| `AD_TRUSTSTORE_PASSWORD` | *(empty)*                                      | Truststore password |
| `AD_TRUSTSTORE_TYPE`   | `PKCS12`                                         | Truststore format (`PKCS12` or `JKS`) |
| `AD_VERIFY_HOSTNAME`   | `true`                                           | Verify LDAPS certificate SAN/CN against URL host (`false` requires `AD_TRUSTSTORE`) |
| `AD_VERIFY_CERTIFICATE`| `true`                                           | `false` disables all TLS certificate checks (`CERT_NONE`, logs warning) |
| `SESSION_COOKIE_SECURE`| `false`                                          | Set `true` behind HTTPS to mark `JSESSIONID` as `Secure` |
| `APP_OTP_ENCRYPTION_KEY` | *(empty)*                                      | Base64 32-byte AES-256-GCM key for encrypting the OTP webhook secret at rest |
| `APP_MODEL_KEY_ENCRYPTION_KEY` | *(built-in value, not secret)* | Encrypts the model keys of chatbots in the database. Set your own value in production and back it up separately |
| `PUBLIC_CHAT_ENABLED`  | `false`                                          | Deployment-level fail-closed switch for `/public/chat/{slug}` and `/api/public/chat/**` |
| `QUOTA_GLOBAL_DAILY_TOKENS` | `0`                                         | Fallback global daily token quota (`0` = unlimited) |
| `QUOTA_GLOBAL_MONTHLY_TOKENS` | `0`                                       | Fallback global monthly token quota (`0` = unlimited) |
| `CHAT_IMAGE_MAX_EDGE`  | `8000`                                           | Longest accepted image edge, read from the header before decode |
| `CHAT_IMAGE_MAX_PIXELS`| `16000000`                                       | Maximum width times height before decode |
| `CHAT_IMAGE_VISION_MAX_EDGE` | `1024`                                     | Longest edge of the PNG copy sent to a declared vision model |
| `CHAT_IMAGE_VISION_MAX_COUNT` | `4`                                       | Images attached to one turn |
| `CHAT_IMAGE_VISION_MODELS` | *(empty — no model receives pixels)*        | Comma-separated chatbot model names allowed to receive image bytes |

## Roles, Cloneable Permission Groups & 3-Tier Token Quotas

Three protected `FixedRole` system groups are idempotently seeded and synchronized by `DataInitializer`:

| Role              | Default Permissions & Behavior |
|-------------------|--------------------------------|
| `ROLE_ADMIN`      | Every `Permission` constant, including private-file, image and `ADMIN_MANAGE_ATTACHMENTS` |
| `ROLE_DEPT_ADMIN` | `CHAT_USE`, `CHAT_FEEDBACK`, `CHAT_VIEW_CITATIONS`, `CHAT_THINKING_TOGGLE`, `CHAT_ADVANCED_TOOLS`, `CHAT_COPY_REPLY`, `CHAT_COPY_CODE`, `CHAT_DOWNLOAD_VISUAL`, `CHAT_ATTACH_FILE`, `CHAT_DOWNLOAD_ATTACHMENT`, `CHAT_ATTACH_IMAGE`, `CHAT_VIEW_IMAGE_THUMBNAIL`, `CHAT_DOWNLOAD_IMAGE`, `CHAT_VIEW_OCR_TEXT`, `CHAT_USE_IMAGE_OCR`, `CHAT_USE_IMAGE_VISION`, `DEPT_MANAGE_CHATBOTS`, `DEPT_MANAGE_DOCUMENTS`. Department scope only. No `ADMIN_MANAGE_ATTACHMENTS`. |
| `ROLE_USER`       | `CHAT_USE` and `CHAT_FEEDBACK` — chat with assigned department chatbots and rate replies; no RAG citations, no Deep Reasoning toggle, no file or image upload, no admin routes |

- **Cloneable & Custom Groups (`/admin/roles`, `RoleService`):** Built-in or custom `Role` entities can be cloned or created from scratch with any subset of `Permission` values. `UserService` projects granted permissions as `PERM_<NAME>` Spring Security authorities, and `User.hasPermission(Permission)` checks effective permissions across assigned roles.
- **Per-Chatbot Department-Manager Isolation (`ChatbotAccessService.isManagerOf` / `hasPermissionForChatBot`):** A user who is a department manager (`ROLE_DEPT_ADMIN` or any custom `DEPT_MANAGE_*` role) for Department A can simultaneously be granted regular-user access to another department's Chatbot B (via `chatbot_members`, `chatbot_departments`, `chatbot_role_limits`, or self-service `/account/access`). On Chatbot A they keep full manager capabilities (citations, deep reasoning toggle, private attachments, advanced tools, and department management), whereas on Chatbot B their department-manager role is automatically scoped down to `FixedRole.ROLE_USER` chat rights (`CHAT_USE`, `CHAT_FEEDBACK`, `TICKET_USE`), document ACL limits apply, and all administrative routes (`/admin/chatbots`, `/admin/documents`, `/admin/access`, `/admin/tickets`) stay strictly closed for Chatbot B (`chatbot_departments` grants chat use only, never management).
- **Per-Chatbot Delegated Group Ownership (`ChatbotRoleGrant`, `ChatbotDelegationService`, Flyway `V2`):** Administrators can bind any group to specific chatbots with three independent capabilities: `canManageRag` (`BOT_GRANT_MANAGE_RAG` — upload, assign/detach, re-index, and delete RAG files exclusively for those chatbots), `canEditSettings` (`BOT_GRANT_EDIT_SETTINGS` — edit safe operational fields such as `systemPrompt`, `description`, `icon`, and feature toggles while keeping department, name, `ragFilterKey`, LLM provider/URL/key/model/sampling parameters, creation, and deletion locked), and `canAuditChats` (`BOT_GRANT_AUDIT_CHATS` — view `/admin/chats` filtered strictly to those chatbots). Cloning a group clones its per-chatbot grants.
- **Per-Chatbot LLM Sampling Parameters (`ChatBot` + `LlmService`):** Each chatbot optionally configures `llmTemperature` (`0..2`), `llmTopP` (`0..1`), `llmFrequencyPenalty` (`-2..2`), `llmPresencePenalty` (`-2..2`), and `llmMaxTokens` across `GLOBAL`, `OPENAI_COMPATIBLE`, and `OLLAMA` backends; leaving any field blank preserves the model/server default.
- **Unified Flyway Migrations (`classpath:db/migration`):** All schema changes live in one unified migration location (no separate `common` / `postgresql` directories): `V1__relational_schema.sql` is the production baseline and `V2__PlatformSchema.java` consolidates the first post-V1 relational and PostgreSQL/pgVector schema objects. V2 is already applied in production, so every later change needs a new version (`V3__document_enabled.sql` onwards).
- **3-Tier Token Quotas (`TokenQuotaService`):** Enforces daily and monthly `inputTokens + outputTokens` limits before sync/streaming turns (`QuotaExceededException` -> HTTP `429`), resolving `User override (-1 = unlimited) -> max(Group limits) -> Global AppSetting (/admin/settings)`.
- **Chat Auditing & Deleted Conversation Archive (`/admin/chats`, Flyway `V18`):** Users with `ROLE_ADMIN`, `ADMIN_AUDIT_CHATS`, or per-chatbot audit grants can inspect active user conversations read-only. When a user deletes a conversation, if `AppSettingService.getChatArchiveRetentionDays()` is `0` it is hard-deleted immediately; otherwise (`-1` or `1..3650`) it is soft-deleted (`archived_at`, `archived_by`), hidden from the owner and from non-admin auditors, and visible exclusively to `ROLE_ADMIN` under `/admin/chats?view=archived` (with optional manual permanent purge at `POST /admin/chats/{id}/purge`). `/admin/feedback` leaves archived conversations out, and `/admin/attachments` shows their files only to `ROLE_ADMIN`. `ChatArchiveRetentionService` runs nightly (`app.chat.archive.purge-cron`) to permanently purge expired archived conversations and their private attachments (`-1` disables automatic purge).
- **External pgVector & File Ingestion API (`/api/v1/external`, `ApiKeyAuthenticationFilter`):** Authenticates `pck_<24-hex-keyId>_<secret>` tokens (SHA-256 hashed in `api_keys`, managed at `/admin/api-keys`). `ExternalVectorIngestionService` + `PgVectorJdbcChunkStore` store optional raw files in `./data`, validate vector dimensions against `PGVECTOR_DIMENSIONS`, batch-upsert pre-computed `float[]` embeddings directly into `vector_store`, return `documentId`, and delete both `vector_store` rows and `data/` files via `DELETE /api/v1/external/documents/{id}`.

## Real-Time Streaming, Document Storage (`data/`) & Scoped RAG

- **SSE Streaming (`POST /api/chat/stream`):** Uses short database transactions (`ChatService.prepareStreamingTurn` and `finalizeStreamingTurn`) around reactive `LlmService.streamChat` (`Flux<String>`), emitting `meta`, `citations`, `token`, and `done` SSE events. Aborting from the browser (`AbortController`) disposes the upstream LLM stream and persists any partial response.
- **Local Disk Document Storage (`./data`):** `DocumentStorageService` streams uploaded files into `data/documents/<uuid>/<safeFilename>` while computing SHA-256 and preventing path traversal. `data/` is git-ignored and volume-mounted in `deploy/docker/app/docker-compose.yml`.
- **Disabled documents:** `KnowledgeDocument.enabled=false` (Flyway V3) writes `document_scope="DISABLED"` to the live chunks, which matches no retrieval predicate, and catalog queries require `d.enabled`. The file and embeddings stay, and re-indexing keeps the state. Any new query over `vector_store` or `knowledge_documents` that feeds an answer must respect it.
- **Database reports (`report` package, Flyway V5):** `ReportDatabase` owns a private read-only pool to one external database set in `app.report-db.*`. It is never a `DataSource` bean. Administrators store one `SELECT` per `DataReport`. `ReportPlanner` asks the model for a report id and filter values only, `ReportValues` validates and binds them, and SQL text is never sent to the model. `ReportAccess` requires both an assigned chatbot and an assigned department, and fills `:allowed_departments` and `:current_username`. Never add these two to the prompt or accept them from the model. `ChatService.openEvidence` tries reports before retrieval. Figures reach the user through `RagRetrievalResult.appendix`, written by the application. `ReportDatabase` reads up to `SCAN_ROWS` rows for the count and the totals of `total_columns` (Flyway V7), and leaves them out when the result is larger. A partial total must never be shown. `max_rows` limits only the listed rows, never the figures. A list value is bound only inside `IN (:name)`. When the model gives several values to a filter with one value, ask the user, because dropping them would run the report without the filter. Report failures must not break ordinary chat. All report routes require `ROLE_ADMIN`.
- **Reply feedback:** `CHAT_FEEDBACK` shows the rating buttons and is checked again in `FeedbackService`. `ADMIN_REVIEW_FEEDBACK` opens `/admin/feedback`. `message_feedback` (Flyway V4) copies the question, answer and sources, so a regenerated reply keeps its report, and deleting the conversation deletes the copy. A changed rating returns to the queue. Permission names are listed in the `role_permissions_known` database constraint, so every new `Permission` needs a migration that replaces it.
- **Admin lists:** Users, documents, conversations, attachments and feedback are searched and paged in the database, 25 rows per page (`PageView`, `TextSearch`, `DocumentFilters`). Departments, chatbots, groups and API keys are short lists and are paged in memory. A new list needs a GET form with id `listFilter` and the fragments in `fragments/pager.html`. `ListStateInterceptor` returns a row action to the same search and page. `DocumentFilters.visibleTo` must stay equal to the access rule in `KnowledgeDocumentService.listDocumentsForUser`.
- **File storage backend:** `APP_STORAGE_TYPE=s3` stores documents and private chat files in one S3-compatible bucket. The bucket must exist, and a wrong bucket or key stops the start. The brand logo always stays under `./data`.
- **Attachment retention:** `AttachmentRetentionService` runs hourly and deletes private chat files older than `AppSettingService.getAttachmentRetentionDays()`, counted from upload. It is off by default because deletion cannot be undone. Knowledge documents and message text are never affected.
- **Private images:** PNG and JPEG stay under `data/chat-attachments` and out of `vector_store`. `CHAT_ATTACH_FILE` never implies PNG or JPEG. Header width, height and pixel count are rejected before decode. OCR uses the local Tika OCR lane. Pixels reach the model only with `CHAT_USE_IMAGE_VISION` and a model listed in `CHAT_IMAGE_VISION_MODELS`. Thumbnail and OCR routes are owner-scoped: `GET /api/chat/attachments/{id}/thumbnail` and `GET /api/chat/attachments/{id}/ocr`.
- **Document processing** — Flyway V10 separates leased jobs from published document state. The shared Tika worker takes one ready item per instance in priority order. Preserve token checks on batch writes and atomic publication. Scope edits update live metadata immediately. Native file scanning via internal clamd requires explicit RAG_CLAMD_ENABLED=true and is disabled by default. Keep the optional Compose overlay offline. Catalog recovery and manual enrichment use low-priority jobs.

- **Hierarchical Departments (`parent_id`):** `Department` supports multi-level parent/child trees (`Department.parent`). `DepartmentHierarchyUtil.expandWithDescendants` grants users and `ROLE_DEPT_ADMIN` accounts in a parent department (e.g. `IT`) automatic access to chatbots and RAG documents of all descendant sub-departments (e.g. `Helpdesk`, `Network`) while preventing cycles and upward leakage.
- **Per-Chatbot & Global RAG Scoping:** Each `KnowledgeDocument` is either `globalScope=true` (`document_scope="GLOBAL"`) or scoped to specific `assignedChatBots` (`document_scope="SCOPED"`, `assigned_chatbot_ids="1,4"`), enforced in `LlmService.retrieveRag` alongside legacy `chatbot_id` tags.

## RAG Metadata Convention

`vector_store` table (pgVector): columns `id` (uuid), `content` (text), `metadata` (jsonb), `embedding` (vector).

| `chatbot_id` in metadata | Accessible by |
|--------------------------|---------------|
| key absent / `{}`        | Every chatbot (shared document) |
| `"hr"`                   | Chatbots whose `ragFilterKey` contains `hr` |
| `"hr,safety,finance"`    | Chatbots with `ragFilterKey` overlapping any of those tags |
| `["hr", "safety"]`       | Same — JSON array also supported |

## API Endpoints

### Chat UI
| Method | Path                | Description                       |
|--------|---------------------|-----------------------------------|
| GET    | /chat               | Chat home (no bot selected)       |
| GET    | /chat/{chatbotId}   | Open bot; optional `?sessionId=X` |

### Chat REST & SSE API (CSRF enforced — JS sends token via `X-XSRF-TOKEN` / `X-CSRF-TOKEN` header)
| Method | Path                        | Description |
|---|---|---|
| POST   | /api/chat/stream            | Real-time SSE token streaming (`meta`, `citations`, `token`, `done`, `error`); supports `?regenerate=true` |
| POST   | /api/chat/send              | Synchronous JSON message send; returns answer + `citations` |
| POST   | /api/chat/session/new       | Create empty session |
| PATCH  | /api/chat/session/{id}/rename | Rename session inline |
| PATCH  | /api/chat/session/{id}/pin  | Toggle pinned status on session |
| GET    | /api/chat/sessions/search   | Search session titles & message contents |
| GET    | /api/chat/session/{id}/export | Download conversation as UTF-8 Markdown |
| DELETE | /api/chat/session/{id}      | Delete session + messages (ownership-checked) |
| GET, POST | /register | Ask for access without an account. 404 unless registration and mobile sign-in are on |
| GET, POST | /account/access | Ask for a further chatbot as a signed-in user |
| GET, POST | /account/password | Change the own local password (page, CSRF protected) |
| PUT    | /api/chat/message/{id}/feedback | Rate an own assistant reply (`CHAT_FEEDBACK`): `helpful`, optional `reason` and `comment` |
| DELETE | /api/chat/message/{id}/feedback | Withdraw the rating |
| GET    | /api/chat/attachments/{id}/download | Owner download. Images require `CHAT_DOWNLOAD_IMAGE`; other files require `CHAT_DOWNLOAD_ATTACHMENT` |
| GET    | /api/chat/attachments/{id}/thumbnail | Owner PNG thumbnail when `CHAT_VIEW_IMAGE_THUMBNAIL` is granted |
| GET    | /api/chat/attachments/{id}/ocr | Owner OCR text when `CHAT_VIEW_OCR_TEXT` is granted |

### Admin Panel (`ROLE_ADMIN` for all; `ROLE_DEPT_ADMIN` for dashboard, chatbot activation, and documents)
| Method | Path                            | Description |
|---|---|---|
| GET    | /admin                          | Dashboard (entity counters + RAG document count + input/output token totals) |
| GET    | /admin/documents                | RAG Knowledge Base upload & per-chatbot scoping UI |
| GET    | /admin/documents/status         | Live JSON totals, and the job state of the documents in `ids` |
| POST   | /admin/documents/upload         | Upload files to `data/` and queue extraction/embedding |
| POST   | /admin/documents/upload-file    | Upload one file and return JSON. The dialog sends a multi-file selection through this route |
| POST   | /admin/documents/delete         | Delete the selected documents. Access is checked for each document |
| POST   | /admin/documents/validity       | Set `VALID`, `SUPERSEDED`, `DRAFT` or `AUTO` for the selected documents |
| POST   | /admin/documents/enabled        | Enable or disable the selected documents without deleting them |
| POST   | /admin/documents/{id}/assign    | Update global or per-chatbot RAG assignments |
| POST   | /admin/documents/{id}/job       | Pause, resume or change an authorized job priority |
| GET    | /admin/documents/categories     | Document categories. Adding is open to document managers |
| POST   | /admin/documents/categories/save | Add a category. Renaming one needs `ROLE_ADMIN` |
| POST   | /admin/documents/categories/{id}/delete | Delete an unused category (`ROLE_ADMIN` only) |
| POST   | /admin/documents/category       | Add a category to the selected documents or remove it |
| GET    | /admin/access                   | Access requests and members (`ROLE_ADMIN` or a chatbot manager) |
| POST   | /admin/access/requests/{id}/approve, /reject | Decide a request |
| POST   | /admin/access/members/add, /admin/access/members/{id}/limit, /admin/access/members/{id}/remove | Manage members |
| GET    | /admin/access/people, /admin/access/documents | JSON suggestions for the access dialog |
| POST   | /admin/documents/{id}/reindex   | Re-run extraction and vector indexing (`ROLE_ADMIN` only) |
| POST   | /admin/documents/reindex-all    | Queue native documents for background re-chunking and re-embedding (`ROLE_ADMIN` only) |
| POST   | /admin/documents/{id}/delete    | Delete vector chunks, physical file in `data/`, and DB record |
| GET    | /admin/documents/types          | Document types of the catalog (`ROLE_ADMIN` only) |
| POST   | /admin/documents/types/save     | Add a document type, or rename the one in `code` |
| POST   | /admin/documents/types/{code}/delete | Delete a type that no document uses |
| GET    | /admin/reports                  | Approved database reports (`ROLE_ADMIN` only, as all report routes) |
| POST   | /admin/reports/check            | Test the connection to the report database |
| GET    | /admin/reports/new, /admin/reports/{id} | Report form |
| POST   | /admin/reports/save             | Create or update a report |
| POST   | /admin/reports/trial            | Run the typed `SELECT` with trial values and return JSON |
| POST   | /admin/reports/{id}/toggle      | Enable or disable a report |
| POST   | /admin/reports/{id}/delete      | Delete a report. Its audit entries stay |
| GET    | /admin/reports/runs             | Audit list of report runs |
| GET    | /admin/feedback                 | Review queue of rated replies (`ADMIN_REVIEW_FEEDBACK`) |
| POST   | /admin/feedback/{id}/review     | Save the review note and state |
| GET    | /admin/attachments              | Private files of all users (`ADMIN_MANAGE_ATTACHMENTS`) |
| POST   | /admin/attachments/delete       | Delete the selected private files |
| POST   | /admin/attachments/retention    | Set the retention period in days. `0` disables automatic deletion |
| GET    | /admin/users                    | User list (`ROLE_ADMIN` only) |
| POST   | /admin/users/create             | Create user (`ROLE_ADMIN` only) |
| POST   | /admin/users/{id}/update        | Update user (`ROLE_ADMIN` only) |
| POST   | /admin/users/{id}/toggle        | Enable/disable user (`ROLE_ADMIN` only) |
| POST   | /admin/users/{id}/delete        | Delete a user without related data. `ROLE_ADMIN` or `ADMIN_MANAGE_USERS` |
| GET    | /admin/departments              | Department list (`ROLE_ADMIN` only) |
| POST   | /admin/departments/save         | Create or update department (`ROLE_ADMIN` only) |
| POST   | /admin/departments/{id}/delete  | Delete department (`ROLE_ADMIN` only) |
| GET    | /admin/chatbots                 | Chatbot list. A department manager sees only chatbots in their department tree |
| POST   | /admin/chatbots/save            | Create or update chatbot (`ROLE_ADMIN` only). A delegated settings grant may still save operational fields |
| POST   | /admin/chatbots/{id}/toggle     | Enable/disable chatbot. A department manager may toggle only a chatbot in their department tree |
| POST   | /admin/chatbots/{id}/delete     | Delete a chatbot without related data (`ROLE_ADMIN` only) |

## Default Credentials (first startup)
- Username: `admin`
- Password: `admin123`
- **Change immediately in production.**

## Docker PostgreSQL 18.7 + pgVector & App Deployment

`deploy/README.md` is the production guide: required settings, key commands, default passwords, registration and update notes. Update it with every new setting an operator must know.

Deployment manifests live under `deploy/docker/`:
- `deploy/docker/db/` — `docker-compose.yml`, `.env.example`, and `init-pgvector.sql` for PostgreSQL 18.7 + pgVector (`pgvector/pgvector:0.8.7-pg18-trixie`, volume mounted at `/var/lib/postgresql`).
- `deploy/docker/app/` — Multi-stage Java 25 `Dockerfile` (`--target prebuilt` and full source build, Spring Boot `jarmode=tools` layered extraction, non-root JRE runtime), `docker-compose.yml`, `compose.behind-nginx.yml` (internal-only lockdown behind Nginx), and `.env.example` (uses external Tika).
- `deploy/docker/app-tika/` — All-in-one single-container image (`Dockerfile`, `entrypoint.sh`, `config/text.json`, `config/ocr.json`, `docker-compose.yml`, `compose.behind-nginx.yml`, `.env.example`, `README.md`) bundling Java 25 + Apache Tika 4.1 (`fas+eng` OCR + JPEG 2000) with both Tika lanes bound strictly to `127.0.0.1` (ports `9998`/`9999` never exposed externally).
- `deploy/docker/nginx/` — Hardened offline-ready Nginx HTTPS reverse proxy (`docker-compose.yml`, `nginx.conf`, `conf/proxy_params.conf`, `templates/default.conf.template`, `.env.example`, `README.md`) with TLS 1.2/1.3, HTTP→HTTPS redirect, SSE `proxy_buffering off`, HSTS (without duplicating Spring Security's CSP), and an isolated `private-chatbot-proxy-net` network so Spring Boot is reachable only via Nginx and Nginx cannot reach PostgreSQL.
- `deploy/docker/tools/vllm/` — Sample GPU `vLLM` OpenAI-compatible inference Compose stack and `.env.example`.
- `deploy/docker/tools/tika/` — Hardened two-lane Apache Tika 4.1 (`tika-text` on 9998 + `tika-ocr` Persian/English `fas+eng` & JPEG 2000 support on 9999), matching the `file-management` platform architecture.

`deploy/backup/` holds `backup.sh`, `backup.ps1` and the matching restore scripts, which always restore into a new database and folder. Keep the `.ps1` files ASCII. Windows uses zip, because its `tar.exe` crashes on Persian file names.

## Logging

Active log: `ProdLogs/app.log`
Daily archives: `ProdLogs/ArchiveLog/app.YYYY-MM-DD.log.gz`
Retention: 90 days / 2 GB.
App package (`com.hnp`) at `APP_LOG_LEVEL` (default `INFO`); root at INFO.
`ProdLogs/` is in `.gitignore`.

## Known Issues / Gotchas

1. Lombok `sun.misc.Unsafe` warning on Java 25 — harmless, suppressed at runtime.
2. Spring Security emits a WARN about `UserDetailsService` beans — silenced in logback-spring.xml.
3. pgVector `Request failed` warning on RAG search = pgVector server not running; chat still works without RAG.
4. `app.log` path is relative to the working directory (project root when running via `mvnw`).
5. **Per-chatbot LLM API key not cleared on edit**: Leaving the LLM API key field blank on chatbot edit retains the stored key. To clear it, type a new value explicitly.
6. `ChatSession.updatedAt` is set by `@PreUpdate` JPA hook, not manually — only fires on entity updates, not on `save()` of a brand-new session.
