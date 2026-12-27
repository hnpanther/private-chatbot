# Production Readiness Audit & Issue Tracker (`issue.md`)

> Comprehensive, source-verified audit of **Private Chatbot** covering Security, Data Leakage, Data Loss & Durability, Performance & Scalability, Input Validation & Data Integrity, and Architecture.
> Every item includes exact file locations, root cause, operational impact, and a concrete remediation plan.

---

## Review of 2026-12-27

Every finding was compared with the code. The table shows the corrected severity and the result. The sections from 1 on keep the original audit text, so their severity, line numbers and proposed fixes describe commit `7361265`.

## Summary Table

| ID | Category | Severity | Title | Status |
|---|---|---|---|---|
| `SEC-01` | Security / SSRF | **HIGH** | Unvalidated `ChatBot.llmBaseUrl` SSRF & global `AI_API_KEY` exfiltration | Fixed |
| `SEC-02` | Security / Data Isolation | **HIGH** | External RAG API metadata injection + missing fail-closed `application.properties` kill switch | Fixed |
| `SEC-03` | Security / DoS | **HIGH** | Unauthenticated OOM & O(N^2) CPU DoS in `PublicChatService.anonymousSessions` and `LoginAttempts.states` | Fixed |
| `DUR-01` | Data Loss | **HIGH** | Irreversible file deletion inside `@Transactional` before DB commit (exacerbated by swallowed PG SQL errors) | Fixed |
| `PERF-01` | Performance / DB | **MEDIUM** | Missing secondary indexes on core relational tables (`chat_messages`, `chat_sessions`, `knowledge_documents`, `chatbots`, `chat_attachments`, `otp_challenges`) | Fixed |
| `SEC-04` | Security / RBAC | **HIGH** | Vertical privilege escalation to `ROLE_ADMIN` for non-admin holders of `PERM_ADMIN_MANAGE_USERS` | Fixed |
| `SEC-05` | Security / RBAC | **HIGH** | Department admins can downgrade and delete organization-wide `GLOBAL` knowledge documents | Fixed |
| `SEC-06` | Data Leakage | **MEDIUM** | Hidden-source leakage in public chatbots when `publicShowSources=false` | Fixed |
| `SEC-07` | Security / Auth | **MEDIUM** | Fail-open OTP second-step bypass on transient user lookup exception | Fixed |
| `DUR-02` | Data Loss | **HIGH** | Permanent loss of prior reply on failed `regenerate=true` & unrecorded multi-call LLM token usage | Fixed |
| `DUR-03` | Concurrency / Integrity | **MEDIUM** | TOCTOU races bypassing token quotas, public budgets, attachment caps, and OTP attempt limits | Partly fixed |
| `PERF-02` | Performance / DB | **MEDIUM** | HikariCP connection pool exhaustion during 50 MB file/S3 streaming and 300s remote embeddings | Fixed |
| `PERF-03` | Performance / Queries | **LOW** | Uncached per-request DB queries (`BrandModelAdvice` on REST, 27 `app_settings` queries per public turn, duplicate EAGER user graph load) | Fixed in part |
| `PERF-04` | Production Config | **MEDIUM** | Non-production defaults (`spring.thymeleaf.cache=false`, `spring.profiles.active=local`, hardcoded `DEBUG` logback, single-thread scheduler) | Fixed |
| `PERF-05` | Performance / I/O | **HIGH** | Unindexed regex full-table scan in `RagTextRepository.EXACT` & 45s Tomcat thread blocking on single-thread `TikaWorkQueue` | Search fixed |
| `VAL-01` | Input Validation | **MEDIUM** | Unbounded payload sizes on authenticated chat (`ChatRequest`) and external ingestion API (`fileBase64`, chunk counts/sizes) | Fixed |
| `VAL-02` | Input Validation | **MEDIUM** | Missing `@Valid`, direct JPA entity binding (mass assignment), weak edit passwords, and negative quota coercion to unlimited | Fixed |
| `INT-01` | Data Integrity / JPA | **MEDIUM** | Lombok `@Data` on 16 JPA entities, pervasive `FetchType.EAGER`, contradictory cascades, and `RecordUsage` gaps | Fixed in part |
| `ARCH-01` | Architecture | **LOW** | Oversized God classes (`LlmService`, `KnowledgeDocumentService`, `ChatAttachmentService`, `ChatService`) | Open |
| `ARCH-02` | Architecture / Scale | **LOW** | Multi-instance / horizontal scaling blockers (JVM-local caches, sessions, lockouts, rate limits, local-only `logo.png`/`otp.key`) | Open, documented |
| `SEC-08` | Security / RBAC | **MEDIUM** | Deactivated chatbots usable via API & missing server-side checks for `CHAT_USE` and `CHAT_ADVANCED_TOOLS` | Fixed |
| `SEC-09` | Security / Secrets | **MEDIUM** | Hardcoded default `app.llm.key-encryption-key` in `application.properties` & permissive `otp.key` file mode | Fixed in part |
| `SEC-10` | Security / SSRF & Proxy | **LOW** | `OtpWebhookClient` DNS rebinding/fail-open checks, `ApiKeyAuthenticationFilter` global scope, and intranet `X-Forwarded-For` trust | Fixed |
| `VAL-03` | Input Validation | **LOW** | `PgVectorJdbcChunkStore` float32 overflow & zero-vector cosine `NaN`, username case race, `ChatFileInspector` ZIP/PDF gaps | Fixed |
| `INT-02` | Data Integrity / Time | **LOW** | Configured `Asia/Tehran` `Clock` bean ignored in ~60 call sites & orphaned draft/external files | Fixed |
| `PERF-06` | Performance / Leaks | **MEDIUM** | Unclosed OkHttp / JDK `HttpClient` on `LlmService.evictCache()`, N+1 listings, `json` vs `jsonb` metadata, poison-pill job retry | Fixed in part |
| `ARCH-03` | Architecture / Ops | **LOW** | Duplicated logic, 15 ad-hoc `ObjectMapper`s, missing Actuator health/metrics, and raw `500` exception messages / `GET` retry endpoint | Partly open |
| `SEC-11` | Data Leakage | **LOW** | Cover title leak edge case in `WholeDocumentReader` intermediate notes when `CHAT_VIEW_CITATIONS` is absent | Fixed |

---

## Results

| ID | Result |
|---|---|
| `SEC-01` | `OutboundAddress` checks scheme, credentials and special addresses. The global key goes only to the global address. Optional `LLM_ALLOWED_HOSTS`. Only full administrators can set the address, so not critical |
| `SEC-02` | `EXTERNAL_RAG_API_ENABLED=false` by default, reserved metadata keys removed. Needed a valid API key |
| `SEC-03` | Fixed maximum of sessions, addresses and sign-in records. The limit is checked before a session is created |
| `DUR-01` | Files are deleted after the commit. A crash between the two leaves an unused file on the disk, never a record without its file |
| `PERF-01` | Migration V12. V11 was already used |
| `SEC-04` | Checks with the acting user in `UserService`. Groups only for full administrators |
| `SEC-05` | Documents open to every chatbot are changed only by full administrators |
| `SEC-06` | `withoutSources()` also for public chatbots |
| `SEC-07` | The sign-in is refused when the account cannot be read |
| `DUR-02` | The earlier reply stays until the new one is stored, also on the page. All model calls of a turn are counted |
| `DUR-03` | OTP attempts and attachment limits are atomic. Quotas are still checked before an answer, so parallel answers can exceed them slightly. `LLM_MAX_CONCURRENT_PER_USER` bounds this |
| `PERF-02` | External ingestion and private uploads store files and call the embedding server without a transaction |
| `PERF-03` | API calls skip the brand query. Settings are still read by their unique key, which is fast and applies a change at once. The account is still read for each request on purpose, because a disabled account must lose access at once |
| `PERF-04` | Template cache, log level, scheduler threads and connection timeout. The `local` profile only loads an optional file that is not in the JAR, so it stays |
| `PERF-05` | Measured: 25 s for 30,000 passages, and keyword search was dropped after 5 s. V14 stores the search text and numbers, which takes milliseconds. A scope filter alone would not have helped. The wait of up to 45 s for a chat file and the single Tika worker remain |
| `VAL-01` | Limits for messages, attachments, passages and Base64 files |
| `VAL-02` | Validated forms, allowed fields only, password rules on edit, negative limits refused |
| `INT-01` | Relations excluded from `equals` and `toString`, cascade removed, `RecordUsage` completed. Eager loading stays: a change to lazy loading touches every page and showed no measured problem |
| `ARCH-01` | Large classes are a maintenance cost, not a production risk. See ROADMAP 18.12 |
| `ARCH-02` | Applies only to several instances. `deploy/README.md` states that one instance is supported |
| `SEC-08` | Active chatbot and `CHAT_USE` are checked for every message |
| `SEC-09` | The built-in value stays by decision of the owner, with a warning in the log and a step in the guide. `otp.key` is readable only by the service account |
| `SEC-10` | The webhook uses the same address rules, and this server itself only when it is listed as allowed. The name is not pinned between check and call, because only a full administrator sets it. The key filter follows the switch of the API, and the proxy setting is documented |
| `VAL-03` | Vectors with infinite values or only zeros are refused, real ZIP sizes and PDF encryption are checked |
| `INT-02` | The process runs in `APP_TIME_ZONE`. Abandoned drafts are removed after 24 hours. There is no scan for unused files in the storage |
| `PERF-06` | Clients are rebuilt only after a change, list queries reduced, and a file that crashes the process three times is stopped. `json` stays: filters use indexed expressions and a conversion rewrites the table without a measured gain |
| `ARCH-03` | No exception text in answers. The `GET` retry link stays, because reports in saved answers link to it and it is checked for the owner. Health and metrics are open |
| `SEC-11` | The notes of long documents are prepared without titles |

Default passwords and published ports stay as they are by decision of the owner. The steps are in [`deploy/README.md`](deploy/README.md#4-default-passwords-and-open-ports).

---

## 1. Security & Data Leakage

### `SEC-01` [CRITICAL] SSRF via Unvalidated `ChatBot.llmBaseUrl` & Global `AI_API_KEY` Exfiltration
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/controller/AdminController.java` (`L284-L354`)
  - `src/main/java/com/hnp/privatechatbot/service/AdminService.java` (`L172-L189`)
  - `src/main/java/com/hnp/privatechatbot/service/LlmService.java` (`L646-L718`)
- **Problem:** `ChatBot.llmBaseUrl` is persisted and passed directly to OkHttp / JDK `HttpClient` without URL scheme, credential, or host validation. Worse, `LlmService.buildOpenAiClient()` (`L649`) falls back to `globalApiKey` (`nonBlank(ownKey, globalApiKey)`) whenever a custom chatbot's `llmApiKey` is left blank, sending the global `AI_API_KEY` in the `Authorization` header to an arbitrary URL.
- **Impact:** SSRF against internal services (e.g., loopback Tika, metadata endpoints `169.254.169.254`, intranet HTTP panels) and exfiltration of the organization's global `AI_API_KEY`.
- **Remediation:**
  1. Validate `llmBaseUrl` on both save (`AdminService`) and client creation (`LlmService`): allow only `http`/`https`, reject embedded userinfo (`user:pass@`), reject unspecified/link-local/multicast addresses (`0.0.0.0`, `::`, `169.254.0.0/16`), and support an optional `app.llm.allowed-hosts` allowlist in `application.properties`.
  2. Never fall back to `globalApiKey` when `llmProvider != GLOBAL` and `llmBaseUrl` differs from `globalBaseUrl`; require an explicit per-bot key (or placeholder like `EMPTY` for unauthenticated local vLLM).

### `SEC-02` [CRITICAL] External RAG API Metadata Injection & Missing Fail-Closed Feature Switch
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/controller/ExternalRagApiController.java` (`L40-L120`)
  - `src/main/java/com/hnp/privatechatbot/service/ExternalVectorIngestionService.java` (`L203-L216`, `L352-L377`)
  - `src/main/java/com/hnp/privatechatbot/repository/ScopedVectorSearch.java` (`L36-L64`)
  - `src/main/resources/application.properties`
- **Problem:**
  1. `ExternalVectorIngestionService.ingest()` merges caller-supplied `chunk.getMetadata()` before calling `meta.putAll(baseScopeMeta)`. Because `buildScopeMetadata()` omits `assigned_chatbot_ids` when no chatbot IDs are assigned and omits `chatbot_id` when no tags are present, a caller can inject reserved keys (`assigned_chatbot_ids`, `chatbot_id`, `document_scope`, `validity`, `revision`, `document_id`, `section_path`) inside `chunk.metadata` and poison RAG retrieval for arbitrary internal or public chatbots.
  2. Unlike isolated public chatbots (`app.public-chat.enabled=false`), the external vector ingestion API (`/api/v1/external/**`) is always enabled with no deployment-level kill switch.
- **Impact:** Cross-chatbot and public-chatbot knowledge poisoning by any holder of an external API key, plus unnecessary attack surface on deployments that never use external vector ingestion.
- **Remediation:**
  1. **Add a fail-closed kill switch in `application.properties` (default `false`):**
     ```properties
     # Deployment-level hard switch for the external RAG & pgVector ingestion API (/api/v1/external/**).
     # Defaults to false (fail-closed): when false, external ingestion endpoints are completely disabled.
     app.external-rag.enabled=${EXTERNAL_RAG_API_ENABLED:false}
     ```
     When `app.external-rag.enabled=false`:
     - All `/api/v1/external/**` routes immediately return `404 Not Found` (and `ApiKeyAuthenticationFilter` skips authenticating requests).
     - `/admin/api-keys` clearly indicates the feature is disabled by deployment configuration and blocks creating/activating keys (mirroring the `PUBLIC_CHAT_ENABLED=false` pattern).
  2. **Sanitize external chunk metadata unconditionally (even when enabled):** Strip/reject all reserved system metadata keys (`document_scope`, `assigned_chatbot_ids`, `chatbot_id`, `document_id`, `source`, `chunk_index`, `validity`, `revision`, `page`, `page_end`, `unit_label`, `section_path`, `context_header`, `sheet_header`) from `chunk.getMetadata()` before writing, or place caller metadata under a dedicated `custom_` prefix.
  3. Update `deploy/docker/app/.env.example`, `deploy/docker/app-tika/.env.example`, `docker-compose.yml`, and `README.md` with `EXTERNAL_RAG_API_ENABLED=false`.

### `SEC-03` [CRITICAL] Unauthenticated OOM & O(N^2) CPU DoS in `PublicChatService` and `LoginAttempts`
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/PublicChatService.java` (`L66`, `L200`, `L232-L246`, `L456-L459`)
  - `src/main/java/com/hnp/privatechatbot/controller/PublicChatController.java` (`L68`, `L88`, `L114`)
  - `src/main/java/com/hnp/privatechatbot/security/LoginAttempts.java` (`L32`, `L61`, `L80-L103`, `L159-L163`)
- **Problem:**
  1. In `PublicChatService.prepareTurn()`, `anonymousSessions.computeIfAbsent(...)` runs **before** IP rate limiting (`tryConsumeIpQuota`) and concurrency gating, has no maximum size cap, and runs a full `entrySet().removeIf(...)` scan on every turn. Cookie-less requests also allocate unbounded Tomcat `HttpSession` objects via `request.getSession(true)` before rate limiting.
  2. In `LoginAttempts.failed()`, `forgetExpired(now)` only removes entries older than `lock-minutes` (15 min) with no hard capacity cap. Submitting >10,000 random usernames within 15 minutes grows `states` unboundedly and triggers an O(N) scan on every subsequent failed login (O(N^2) CPU).
- **Impact:** Unauthenticated remote memory exhaustion (OOM crash) and CPU starvation.
- **Remediation:**
  1. In `PublicChatController` / `PublicChatService`, enforce `tryConsumeIpQuota(clientIp)` **before** calling `request.getSession(true)` or allocating an `AnonymousSession`.
  2. Bound `anonymousSessions`, `ipWindows`, and `LoginAttempts.states` with strict maximum capacities (e.g., bounded LRU or Caffeine cache with `maximumSize` + TTL), and move periodic cleanup off the hot request path (scheduled sweep only).

### `SEC-04` [HIGH] Privilege Escalation to `ROLE_ADMIN` via `PERM_ADMIN_MANAGE_USERS`
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/config/SecurityConfig.java` (`L153-L154`)
  - `src/main/java/com/hnp/privatechatbot/service/UserService.java` (`L176-L289`, `L314-L322`)
  - `src/main/java/com/hnp/privatechatbot/service/RoleService.java` (`L58-L156`)
- **Problem:** Delegated non-admin holders of `PERM_ADMIN_MANAGE_USERS` can access `/admin/users/**` and `/admin/roles/**`. Unlike `deleteUser()`, `createUser`, `updateUser`, `toggleUserEnabled`, `RoleService.saveRole`, and `RoleService.cloneRole` do not restrict modifying `ROLE_ADMIN` accounts or assigning `ROLE_ADMIN` / higher permissions than the actor holds.
- **Impact:** Complete vertical privilege escalation to full `ROLE_ADMIN` (including external database SQL report authoring).
- **Remediation:** Enforce actor privilege checks in `UserService` and `RoleService`: only `ROLE_ADMIN` may create, edit, toggle, or assign `ROLE_ADMIN`, and non-admin actors may only grant permissions that are a subset of their own effective permissions (or restrict `/admin/roles/**` strictly to `ROLE_ADMIN`).

### `SEC-05` [HIGH] Department Admins Can Downgrade and Delete `GLOBAL` Knowledge Documents
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/KnowledgeDocumentService.java` (`L214-L218`, `L371`, `L404-L447`, `L1178-L1184`)
- **Problem:** `loadAuthorizedDocument` (`L1178`) checks `ownsDepartment` without `!doc.isGlobalScope()`, and `updateAssignments` sets `doc.setGlobalScope(false)` for non-full-admins without rejecting `GLOBAL` documents. A department admin whose department matches `doc.getDepartment()` can convert a `GLOBAL` document to `SCOPED` and immediately disable or delete it (and pause/control its indexing job).
- **Impact:** Unauthorized removal of organization-wide knowledge base documents.
- **Remediation:** Add `&& !doc.isGlobalScope()` to `ownsDepartment` in `loadAuthorizedDocument` (`L1178`), reject non-full-admin mutations on `doc.isGlobalScope()` in `updateAssignments()` and `controlJob()`, and avoid binding `GLOBAL` documents to a single uploader's department (`doc.setDepartment(null)` when `globalScope=true`).

### `SEC-06` [HIGH] Hidden-Source Leakage in Public Chatbots (`publicShowSources=false`)
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/PublicChatService.java` (`L253-L257`)
  - `src/main/java/com/hnp/privatechatbot/service/LlmService.java` (`L422-L454`)
- **Problem:** When `bot.isPublicShowSources()` is `false`, `PublicChatService` omits the `citations` JSON list and tells the LLM not to reveal sources, but never strips `[source | location]` headers/filenames via `rag.withoutSources()`.
- **Impact:** Anonymous visitors can extract internal filenames and section headers via prompt injection.
- **Remediation:** Call `if (rag != null && !bot.isPublicShowSources()) { rag = rag.withoutSources(); }` in `PublicChatService.prepareTurn()` (matching internal `ChatService.java:637-639`).

### `SEC-07` [HIGH] Fail-Open OTP Second-Step Bypass on Exception
- **Location:** `src/main/java/com/hnp/privatechatbot/security/OtpAwareAuthenticationSuccessHandler.java` (`L51-L58`)
- **Problem:** If `userService.findByUsername(...)` throws an exception during post-password OTP routing, the `catch` block falls through to `super.onAuthenticationSuccess(...)`, signing the user in without verifying OTP.
- **Impact:** Transient database or pool errors silently bypass mandatory 2FA.
- **Remediation:** Fail closed in the `catch` block: clear `SecurityContextHolder`, invalidate/remove `SPRING_SECURITY_CONTEXT` from session, log the error, and redirect to `/login?otpError=unavailable`.

### `SEC-08` [MEDIUM] Deactivated Chatbot API Bypass & Missing Server-Side `CHAT_USE` / `CHAT_ADVANCED_TOOLS` Checks
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/ChatService.java` (`L163-L175`, `L237-L244`, `L570-L585`)
  - `src/main/java/com/hnp/privatechatbot/controller/ChatApiController.java` (`L168`, `L374`, `L452`, `L537`)
- **Problem:** `ChatService.verifyAccess()` does not reject `chatBot.isActive() == false` or verify `Permission.CHAT_USE`; rename, pin, Markdown export, and `regenerate=true` do not enforce `Permission.CHAT_ADVANCED_TOOLS` server-side.
- **Remediation:** Enforce `chatBot.isActive()` and `user.hasPermission(Permission.CHAT_USE)` in `ChatService.verifyAccess()` / `ChatController`, and verify `Permission.CHAT_ADVANCED_TOOLS` on rename, pin, export, and regenerate endpoints.

### `SEC-09` [MEDIUM] Hardcoded Default Model-Key Cipher Secret & Permissive `otp.key` Permissions
- **Locations:**
  - `src/main/resources/application.properties` (`L86`)
  - `src/main/java/com/hnp/privatechatbot/service/ModelKeyCipher.java` (`L24-L27`, `L56-L84`)
  - `src/main/java/com/hnp/privatechatbot/service/AppSettingService.java` (`L413-L418`)
- **Problem:** `app.llm.key-encryption-key` defaults to a constant committed in source control (silencing the missing-key warning), and auto-generated `data/security/otp.key` is created with default umask (`0644`) instead of owner-only `0600`.
- **Remediation:** Remove the committed constant (or detect it and log a loud startup error / fail fast in production), set POSIX `0600` on generated `otp.key`, and support forcing admin password rotation on first login.

### `SEC-10` [MEDIUM] `OtpWebhookClient` SSRF/DNS Rebinding, Global `ApiKeyAuthenticationFilter`, and Intranet `X-Forwarded-For`
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/OtpWebhookClient.java` (`L62-L91`, `L134-L142`)
  - `src/main/java/com/hnp/privatechatbot/security/ApiKeyAuthenticationFilter.java` (`L43-L52`)
  - `src/main/resources/application.properties` (`L73`)
- **Problem:**
  1. `OtpWebhookClient` checks only `InetAddress.getByName()` (single record), fails open on DNS error, and allows loopback/intranet HTTPS when `allowedHostsCsv` is blank.
  2. `ApiKeyAuthenticationFilter` runs on all routes instead of only `/api/v1/external/**`, populating a `String` principal on user endpoints.
  3. `server.forward-headers-strategy=native` trusts `X-Forwarded-For` from all RFC1918 intranet IPs by default if the app is accessed directly without Nginx.
- **Remediation:**
  1. Use `InetAddress.getAllByName()` and fail closed on resolution errors; require an explicit `allowedHosts` allowlist in production (or block loopback unless allowlisted).
  2. Override `shouldNotFilter()` in `ApiKeyAuthenticationFilter` to match only `/api/v1/external/**`.
  3. Configure `server.tomcat.remoteip.internal-proxies` via env var (`TRUSTED_PROXIES`) restricted to the Nginx/LB subnet, or lock Spring Boot behind `compose.behind-nginx.yml`.

### `SEC-11` [LOW] Cover Title Edge Case in `WholeDocumentReader` Hidden-Source Mode
- **Location:** `src/main/java/com/hnp/privatechatbot/service/WholeDocumentReader.java` (`L148-L156`, `L208-L211`)
- **Problem:** Intermediate note generation strips context headers but not cover-page titles/document numbers when `hidden == true`.
- **Remediation:** Apply `CatalogExtractor.withoutTitle(chunk, ...)` inside `WholeDocumentReader` whenever `hidden == true`.

---

## 2. Data Loss & Durability

### `DUR-01` [CRITICAL] Irreversible File Deletion Inside `@Transactional` Before DB Commit
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/KnowledgeDocumentService.java` (`L500-L514`, `L1047-L1071`)
  - `src/main/java/com/hnp/privatechatbot/service/ExternalVectorIngestionService.java` (`L267-L294`)
  - `src/main/java/com/hnp/privatechatbot/service/ChatAttachmentService.java` (`L371-L380`, `L416-L429`, `L758-L767`, `L796-L813`)
- **Problem:** `storageService.deleteQuietly(...)` destroys physical files on disk/S3 inside `@Transactional` methods **before** DB commit. Furthermore, catching SQL exceptions in `deleteExistingVectorChunks()` / `deleteDocumentById()` leaves the PostgreSQL transaction in `25P02` aborted state, rolling back the DB delete **after** the file is permanently gone. `ExternalVectorIngestionService.deleteDocumentById()` also omits `jobs.lockDocument(documentId)`.
- **Impact:** Permanent, unrecoverable file loss with broken DB records and orphaned `vector_store` chunks.
- **Remediation:**
  1. Never delete files before DB commit: register a `TransactionSynchronizationManager.registerSynchronization` `afterCommit()` callback (or outbox cleanup table) so disk/S3 objects are removed only after PostgreSQL commits.
  2. Run `jdbcChunkStore.deleteByIds()` in a clean savepoint or handle errors properly without aborting the outer transaction silently; acquire `jobs.lockDocument(documentId)` in `ExternalVectorIngestionService.deleteDocumentById()`.

### `DUR-02` [HIGH] Data Loss on Failed Streaming `regenerate=true` & Unrecorded Token Consumption
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/ChatService.java` (`L371-L409`, `L743-L764`)
  - `src/main/java/com/hnp/privatechatbot/controller/ChatApiController.java` (`L141`, `L197-L225`, `L286-L380`)
- **Problem:** `prepareStreamingTurn()` deletes and commits the removal of the previous `ASSISTANT` message before the LLM responds; if streaming fails or disconnects before the first token, the previous answer is permanently lost. Also, `WholeDocumentReader` and `materializeSections()` may perform up to 8 LLM calls whose tokens are never recorded in `TokenQuotaService` if the stream aborts, and `bindToSession()` runs in a separate transaction after `prepareStreamingTurn()`.
- **Remediation:**
  1. Defer deletion/replacement of the prior assistant message to `finalizeStreamingTurn()` (only replace when a non-empty replacement reply is persisted).
  2. Accumulate and persist token usage from multi-step helpers (`WholeDocumentReader`, `materializeSections`) even on stream cancellation/failure.
  3. Bind draft attachments inside the same transaction as `prepareStreamingTurn()` / `sendMessage()`.

### `DUR-03` [HIGH] Concurrency Races (TOCTOU) on Quotas, Public Budgets, Attachment Limits & OTP Verification
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/TokenQuotaService.java` (`L78-L105`)
  - `src/main/java/com/hnp/privatechatbot/service/PublicChatService.java` (`L162`, `L211-L271`, `L300-L314`, `L345-L356`)
  - `src/main/java/com/hnp/privatechatbot/service/OtpAuthService.java` (`L253-L318`)
  - `src/main/java/com/hnp/privatechatbot/service/ChatAttachmentService.java` (`L125-L134`)
- **Problem:**
  1. `OtpAuthService.verify()` reads `OtpChallenge` without `FOR UPDATE`, allowing concurrent requests to exceed 5 guesses or double-consume a valid code.
  2. `TokenQuotaService` checks daily/monthly usage without per-user reservation, so parallel sessions can overshoot quotas.
  3. `PublicChatService` passes `sessionId = null` to `chatCapacity` (no per-anonymous-session serialization), reads non-volatile `AnonymousSession.tokensUsed` unlocked, and increments daily usage only after completion.
  4. `ChatAttachmentService.upload()` has no per-user lock around storage/count checks.
- **Remediation:**
  1. Lock `otp_challenges` with `@Lock(LockModeType.PESSIMISTIC_WRITE)` or atomic SQL `UPDATE ... WHERE consumed_at IS NULL AND cancelled = false AND attempts < max_attempts`.
  2. Serialize public turns per anonymous session key (`synchronized` / per-session in-flight lock), make `tokensUsed` atomic/synchronized, and reserve estimated worst-case tokens upfront (reconciling actual tokens on completion) for strict quota enforcement.

---

## 3. Performance & Scalability

### `PERF-01` [CRITICAL] Missing Secondary Indexes on Core Relational Tables
- **Locations:** `V1__relational_schema.sql`, `V2__PlatformSchema.java`, `V9__otp_webhook_signin.sql`, `V10__public_chatbots.sql`
- **Problem:** Core query/join columns lack indexes, causing full table scans as data grows:
  - `chat_messages`: missing `(session_id, created_at)` and `(created_at)`
  - `chat_sessions`: missing `(user_id, chatbot_id, pinned DESC, updated_at DESC)`, `(chatbot_id)`, `(updated_at)`
  - `knowledge_documents`: missing `(department_id)`, `(status, created_at)`, `(enabled, validity, global_scope)`
  - `chatbots`: missing `(department_id)` and functional unique index on `LOWER(public_slug)` (for `findByPublicSlugIgnoreCase...`)
  - `chat_attachments`: missing `(state, created_at)` and `(created_at)`
  - `otp_challenges`: missing `(expires_at)`
- **Remediation:** Add Flyway migration **`V11__performance_indexes.sql`** creating all missing indexes cleanly (with portable H2/PostgreSQL DDL and PostgreSQL-specific functional indexes where needed).

### `PERF-02` [HIGH] HikariCP Pool Exhaustion During File/S3 I/O and Remote Embeddings
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/ChatAttachmentService.java` (`L108-L193`, `L220-L256`)
  - `src/main/java/com/hnp/privatechatbot/service/ExternalVectorIngestionService.java` (`L93-L244`)
- **Problem:** `@Transactional` methods hold HikariCP JDBC connections open while streaming 50 MB uploads/downloads to disk/S3, decoding images, and waiting up to 300 seconds on remote `vectorStore.add()` embedding calls.
- **Remediation:** Split I/O and DB work using `TransactionTemplate`: validate and stream files to storage (and compute embeddings) **outside** any DB transaction; open a short DB transaction only for metadata persistence, deleting the staged blob on DB rollback.

### `PERF-03` [HIGH] Uncached Per-Request DB Queries & Duplicate User Graph Loads
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/config/BrandModelAdvice.java` (`L16-L31`)
  - `src/main/java/com/hnp/privatechatbot/service/AppSettingService.java` (`L162-L167`, `L293-L315`)
  - `src/main/java/com/hnp/privatechatbot/security/CurrentAccessFilter.java` (`L68`)
- **Problem:**
  1. `BrandModelAdvice` runs 2 DB queries + 1 filesystem stat on every `@RestController` API call.
  2. `AppSettingService.getPublicChatSettings()` runs 9 individual `app_settings` queries per call (27 queries per public chat turn) with zero caching.
  3. `CurrentAccessFilter` loads the full EAGER `User` graph on every request, and controllers immediately load `User` a second time via `userService.findByUsername(...)`.
- **Remediation:**
  1. Restrict `BrandModelAdvice` to MVC view controllers (`assignableTypes` / `@Controller` only, excluding `@RestController`).
  2. Cache `app_settings` (short TTL or write-through invalidation on save) and load all keys in a single `findAll()` query.
  3. Attach the already-loaded `User` (or projection) to request attributes / `UserPrincipal` so controllers avoid duplicate user-graph queries.

### `PERF-04` [HIGH] Production-Unsafe Defaults (`application.properties`, `logback-spring.xml`, Single-Thread Scheduler)
- **Locations:**
  - `src/main/resources/application.properties` (`L3`, `L15-L16`, `L56`)
  - `src/main/resources/logback-spring.xml` (`L41-L44`)
  - `src/main/java/com/hnp/privatechatbot/PrivateChatbotApplication.java` (`L13`)
- **Problem:** `spring.thymeleaf.cache=false` re-parses templates on every page render; `spring.profiles.active=local` is hardcoded in the base properties; `com.hnp.privatechatbot` is hardcoded at synchronous `DEBUG` logging; `@EnableScheduling` uses a single thread (heavy retention purges block OTP/public session cleanup); HikariCP lacks explicit `connection-timeout` / `leak-detection-threshold`.
- **Remediation:**
  1. Default `spring.thymeleaf.cache=${THYMELEAF_CACHE:true}` (override to `false` only in `application-local.properties`).
  2. Remove `spring.profiles.active=local` from base `application.properties` (activate via IDE/Maven `spring-boot:run -Dspring-boot.run.profiles=local`).
  3. Parameterize Logback app log level (`${APP_LOG_LEVEL:INFO}`) and wrap file appender in `AsyncAppender`.
  4. Configure `spring.task.scheduling.pool.size=${SCHEDULER_POOL_SIZE:4}` and HikariCP timeouts (`connection-timeout=10000`, `leak-detection-threshold=30000`).

### `PERF-05` [HIGH] Unindexed Full-Table Regex Scan & 45s Tomcat Thread Blocking on `TikaWorkQueue`
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/repository/RagTextRepository.java` (`L20-L32`, `L54-L59`)
  - `src/main/java/com/hnp/privatechatbot/service/TikaWorkQueue.java` (`L23-L65`)
  - `src/main/java/com/hnp/privatechatbot/service/ChatAttachmentService.java` (`L603-L641`)
- **Problem:**
  1. `RagTextRepository.EXACT` scans every row in `vector_store` with regex and no SQL scope filter; `TEXT` ranks/sorts globally before filtering in Java.
  2. `TikaWorkQueue` shares one single-threaded lock between 30-minute organizational OCR jobs and interactive chat attachments; `awaitReadable()` sleeps on the Tomcat servlet thread for up to 45s (~112 polling queries).
- **Remediation:**
  1. Push chatbot scope predicates into `RagTextRepository` SQL queries and add a `pg_trgm` GIN index (or identifier token index) for exact/phone lookup.
  2. Separate fast non-OCR / private chat attachment extraction from long organizational OCR jobs (dedicated fast lane / worker), and move `awaitReadable()` onto the SSE virtual thread instead of the Tomcat HTTP request thread.

### `PERF-06` [MEDIUM] HTTP Client Leaks, N+1 Queries, `json` vs `jsonb`, and Poison-Pill Worker Loops
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/LlmService.java` (`L592-L598`, `L632-L695`)
  - `src/main/java/com/hnp/privatechatbot/service/KnowledgeDocumentService.java` (`L1214`)
  - `src/main/java/com/hnp/privatechatbot/service/ChatAttachmentService.java` (`L390-L449`)
  - `src/main/java/com/hnp/privatechatbot/repository/DocumentJobRepository.java` (`L17-L21`)
  - `src/main/java/db/migration/V2__PlatformSchema.java` (`L272-L312`)
- **Remediation:**
  1. Close evicted `OpenAIClientImpl` / `java.net.http.HttpClient` instances in `LlmService.evictCache()` (and `@PreDestroy`).
  2. Replace `catalog.entries().get(doc.getId())` with single-ID lookup `catalog.entries(List.of(doc.getId()))`; add `@EntityGraph` to `ChatAttachmentRepository.searchForAdmin()`; batch citation attachment lookups in `ChatController.chatWithBot()`; push `LIMIT 30` into `ChatSessionRepository.searchUserSessions()`; batch `AttachmentVectorSearch.store()` via `batchUpdate`.
  3. Add `AND attempts < max_attempts` directly in `DocumentJobRepository.DUE` (and increment `attempts` atomically on lease claim) to stop OOM poison-pill loops.
  4. Migrate `vector_store.metadata` from `json` to `jsonb` with a GIN index (`jsonb_path_ops`) for fast filtered HNSW scans.

---

## 4. Input Validation & Data Integrity

### `VAL-01` [HIGH] Unbounded Payload Sizes on Authenticated Chat & External RAG API
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/dto/ChatRequest.java` (`L21-L33`)
  - `src/main/java/com/hnp/privatechatbot/service/ExternalVectorIngestionService.java` (`L124-L129`, `L189-L239`, `L267-L271`)
- **Problem:** `ChatRequest.message` has no `@Size(max = ...)` cap (accepting up to 20 MB strings) and `attachmentIds` has no max count; `ExternalRagApiController` has no byte cap on `fileBase64`, no cap on chunk count/length/metadata size, and no pagination on `GET /api/v1/external/documents`.
- **Remediation:** Add `@Size(max = 32768)` (configurable) on `ChatRequest.message`, `@Size(max = 20)` on `attachmentIds`, explicit limits on external `fileBase64` bytes, max chunks per request (e.g., 2,000), max chars per chunk, and paginate `GET /api/v1/external/documents`.

### `VAL-02` [HIGH] Missing `@Valid`, Mass Assignment, Weak Edit Passwords & Negative Quota Coercion
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/controller/AdminController.java` (`L117-L129`, `L183-L199`, `L284-L354`)
  - `src/main/java/com/hnp/privatechatbot/service/AppSettingService.java` (`L237-L246`, `L280-L296`)
  - `src/main/java/com/hnp/privatechatbot/service/UserService.java` (`L166-L267`)
  - `src/main/java/com/hnp/privatechatbot/service/RoleService.java` (`L69-L160`, `L244-L266`)
- **Problem:** Only 3 endpoints use `@Valid`; `saveChatBot` and `saveDepartment` bind directly to JPA entities; `updateUser` allows 1-char passwords and passwords >72 bytes (silent BCrypt truncation); negative quota inputs (e.g., `-500`) are silently converted into `0` or `-1` (unlimited); long settings overflow `varchar(1000)` in `app_settings`.
- **Remediation:** Introduce validated request DTOs (`@Valid`) for `saveChatBot`, `saveDepartment`, `updateUser`, `saveRole`, and `createApiKey`; enforce consistent 8–72 byte password policy; reject negative values other than explicit `-1` where documented; validate string lengths against DB column limits.

### `VAL-03` [MEDIUM] PgVector Float32/Zero-Vector Validation, Username Case Race & `ChatFileInspector` Gaps
- **Locations:**
  - `src/main/java/com/hnp/privatechatbot/service/PgVectorJdbcChunkStore.java` (`L94-L110`)
  - `src/main/java/com/hnp/privatechatbot/service/UserService.java` (`L175-L180`) & `V1__relational_schema.sql` (`L25`)
  - `src/main/java/com/hnp/privatechatbot/service/ChatFileInspector.java` (`L66-L143`)
- **Remediation:**
  1. In `PgVectorJdbcChunkStore.validateEmbedding()`, verify `Float.isFinite(val.floatValue())` (rejecting `float32` overflow), reject all-zero vectors (preventing cosine `NaN`), and require `expectedDimensions > 0`.
  2. Add a case-insensitive unique index on `LOWER(username)` and catch `DataIntegrityViolationException` cleanly across user/chatbot/report saves.
  3. In `ChatFileInspector`, count actual decompressed bytes while streaming ZIP entries (stopping ZIP bombs when `getSize() == -1`) and check both head and tail (last 512 KB) of PDFs for `/Encrypt`.

### `INT-01` [HIGH] Lombok `@Data` on 16 JPA Entities, Pervasive `FetchType.EAGER`, and `RecordUsage` Gaps
- **Locations:** `src/main/java/com/hnp/privatechatbot/entity/*.java`, `src/main/java/com/hnp/privatechatbot/entity/Department.java` (`L62`), `src/main/java/com/hnp/privatechatbot/service/RecordUsage.java` (`L23-L56`)
- **Problem:** `@Data` generates recursive `equals`/`hashCode`/`toString` on bidirectional JPA entities (`ChatSession` <-> `ChatMessage`) and breaks `HashSet` invariants on ID generation; pervasive `FetchType.EAGER` causes cascading N+1 queries; `Department.chatBots` still declares `CascadeType.ALL`; `RecordUsage` does not check `public_chat_usage` or `otp_challenges` before deletion.
- **Remediation:** Replace `@Data` with `@Getter`/`@Setter` and stable entity `equals`/`hashCode`; move associations to `FetchType.LAZY` + explicit `@EntityGraph` / `JOIN FETCH`; remove `CascadeType.ALL` from `Department.chatBots`; add `public_chat_usage` and `otp_challenges` checks in `RecordUsage`.

### `INT-02` [MEDIUM] Ignored `Asia/Tehran` `Clock` Bean & Orphaned Draft/External Files
- **Locations:** `AppConfig.java` (`L175`), 60 `LocalDateTime.now()` / `LocalDate.now()` call sites, `ChatAttachmentService.java` (`L779-L793`), `ExternalVectorIngestionService.java` (`L115-L130`)
- **Remediation:** Inject the configured `Clock` bean across `TokenQuotaService`, `PublicChatService`, `OtpAuthService`, `ApiKeyService`, `AttachmentRetentionService`, and `ShamsiDateUtil`; validate external ingest payloads before writing files to disk/S3; schedule automatic cleanup of abandoned `DRAFT` / `EXPIRED` attachments.

---

## 5. Architecture & Operational Maintainability

### `ARCH-01` [HIGH] Oversized God Classes
- **Locations:** `LlmService.java` (1,497 lines), `KnowledgeDocumentService.java` (1,276 lines), `PersianPdfSupport.java` (943 lines), `ChatAttachmentService.java` (909 lines), `ChatService.java` (851 lines), `ChatApiController.java` (656 lines).
- **Remediation:** Decompose into focused single-responsibility components:
  - `LlmService` → `LlmClientFactory` (with lifecycle close), `RagOrchestrator`, `PromptAssembler`, `LlmStreamingService`.
  - `KnowledgeDocumentService` → `DocumentAccessService`, `DocumentLifecycleService`, `DocumentIngestionWorker`.
  - Consolidate duplicated RBAC checks across controllers/services into a single `AuthorizationService`.

### `ARCH-02` [HIGH] Multi-Instance / Horizontal Scaling Blockers
- **Locations:** `LlmService.clientCache`, `LoginAttempts.states`, `PublicChatService` (`anonymousSessions`, `ipWindows`, `publicInFlight`), `ChatCapacity`, `OtpAuthService.ipRequests`, `AppSettingService` (`data/brand/logo.png`, `data/security/otp.key`), `ChatAttachmentExtractionService` (`@PostConstruct` reset without `FOR UPDATE`).
- **Remediation (when scaling beyond 1 replica):**
  - Store `brand/logo.png` in `BlobStore` (or DB) and require `APP_OTP_ENCRYPTION_KEY` via environment variable.
  - Detect chatbot config changes via `updated_at` / version check (or Redis pub/sub) to invalidate `LlmService.clientCache` across replicas.
  - Back HTTP sessions, lockouts, and rate limits with PostgreSQL (Spring Session JDBC) or Redis, and lock attachment extraction rows with `FOR UPDATE SKIP LOCKED`.

### `ARCH-03` [MEDIUM] Duplicated Helpers, Observability Gaps & Minor Controller Hygiene
- **Locations:** 15 manual `new ObjectMapper()` instances, `pom.xml` (no Actuator/Micrometer), `ChatApiController.java` (`L142`, `L368`, `L433`), `ExternalRagApiController.java` (`L81`, `L101`).
- **Remediation:**
  1. Inject Spring's managed `ObjectMapper` instead of instantiating 15 separate instances.
  2. Restrict `ChatApiController.retryAnalysisReport()` to `POST` (remove `GET`) and sanitize HTTP 500 JSON responses so raw `e.getMessage()` is never returned to clients.
  3. Add offline-safe `spring-boot-starter-actuator` + Micrometer metrics (bound to an internal management port or `ROLE_ADMIN`) with real readiness probes for PostgreSQL, storage, and Tika.

---

## 6. Remaining work

The open points are listed in [ROADMAP.md](ROADMAP.md), section 18.12.
