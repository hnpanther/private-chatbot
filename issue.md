# Production Readiness Audit & Issue Tracker (`issue.md`)

> Comprehensive, source-verified audit of **Private Chatbot** covering Security, Data Leakage, Data Loss & Durability, Performance & Scalability, Input Validation & Data Integrity, and Architecture.
> Every item includes exact file locations, root cause, operational impact, and a concrete remediation plan.

---

## Review of 2026-12-30

**Baseline** `8063d11` on a clean tracked tree. All 39 findings (`A01`–`A39`) below were remediated on 2026-12-30 (database migration `V19__audit_hardening.sql`, application services/controllers, backup scripts, and Maven test configuration) and verified with the full automated test suite (including PostgreSQL 18.7 Testcontainers and `Audit20261230HardeningTest`). The original audit descriptions are preserved underneath the remediation table for traceability.

### Remediation Summary (`A01`–`A39`)

| ID | Priority | Status | Summary of Fix |
|---|---|---|---|
| `A01` | P0 | Fixed | Removed tag-based matching from public SQL and Java retrieval checks (`ScopedVectorSearch`, `LlmService`); `ChatbotAccessService.publicDocuments` always returns an explicit non-null set of assigned, enabled, non-global, unrestricted document IDs. |
| `A02` | P0 | Fixed | `KnowledgeDocumentService.updateAssignmentsAtomically` locks the document once and validates categories, assignments, and restricted audience (`ChatbotAccessService.validateDocumentAudience`) before mutating relational or vector state in a single transaction. |
| `A03` | P0 | Fixed | `DataInitializer` records durable `security.bootstrap.completed` marker in `app_settings`, checks `existsByRoleName("ROLE_ADMIN")`, never recreates a retired admin, generates a 24-char random password to a `0600` local file when unconfigured, and never logs passwords; DB Compose binds `127.0.0.1` and requires `POSTGRES_PASSWORD`. |
| `A04` | P1 | Fixed | `ChatController` rejects cross-bot `sessionId` mismatches before loading messages and uses the session's actual chatbot; `ChatService` enforces current chatbot access on search and exports. |
| `A05` | P1 | Fixed | Excluded archived sessions (and attachment-linked archived sessions) from `AnalysisSnapshotRepository`, `AnalysisReportRepository`, non-admin `ChatAttachmentService.listForAdmin` totals, and row-locked `deleteByAdmin`. |
| `A06` | P1 | Fixed | Added `roleHasDataGrants` and `userHasDirectDataGrants` checks in `ChatbotAccessRepository` / `UserService` so delegated account managers cannot assign roles with data grants, outside departments, or edit users with direct data grants. |
| `A07` | P1 | Fixed | Added `users.security_version` (`V19`), propagated to `UserPrincipal`, `CurrentAccessFilter`, and `OtpChallenge`; credential/OTP/login-type/contact changes bump `securityVersion` and cancel pending OTP challenges. |
| `A08` | P1 | Fixed | `AppSettingService.OtpWebhookSettings` exposes `secretUnreadable` and refuses ephemeral in-memory key fallback; `OtpWebhookClient` fails closed without sending unsigned webhook requests when secret decryption fails. |
| `A09` | P1 | Fixed | Added `@Order(1)` stateless key-only `externalApiFilterChain` in `SecurityConfig`; added per-key `scopes` (`INGEST`/`READ`/`DELETE`/`ADMIN`), `allowedChatbotIds`, and `createdByApiKeyId` provenance (`V19`) enforced across `ExternalRagApiController` and `ExternalVectorIngestionService`. |
| `A10` | P1 | Fixed | `AdminController.saveChatBot` clears stored `llmApiKey` when provider or normalized base URL changes with a blank key field; `AppConfig.buildOpenAiEmbeddingModel` does not forward `globalApiKey` to a distinct embedding server origin. |
| `A11` | P1 | Fixed | `ChatAttachmentService.promptContext` and `AttachmentRetrievalService.eligible` resolve per-bot attachment policy (`policies.resolveForChatBot`) and exclude image OCR text/passages when `canUseOcr()` is false for that bot. |
| `A12` | P1 | Fixed | Repetition guard emits `FinishReasonCategory.TRUNCATED`; `ChatApiController.writeStream` preserves the intact earlier reply on failed/aborted regeneration and logs usage; `static/js/pages/chat.js` removes the replaced row only on SSE `done`. |
| `A13` | P1 | Fixed | `ChatApiController.streamMessage` awaits attachment readiness before committing the prompt or claiming draft files. |
| `A14` | P1 | Fixed | `ChatAttachmentService.bindToSession` locks attachments in deterministic sorted ID order (`findByIdForUpdate`); `AttachmentRetentionService` rechecks owner, null session, and expiry under row lock before deletion. |
| `A15` | P1 | Fixed | Backup scripts (`deploy/backup/backup.sh`, `backup.ps1`, `common.ps1`) fail on vanished files and verify DB-referenced blobs exist in `data.tar` (`referenced-files.txt`) before accepting or rotating sets. |
| `A16` | P1 | Fixed | Added durable `blob_delete_queue` table (`V19`) and `BlobDeleteQueueService` outbox with exponential-backoff retries wired into `DocumentStorageService.deleteAfterCommit`. |
| `A17` | P1 | Fixed | Added append-only `token_usage_ledger` (`V19`) and `TokenUsageLedgerService` recording chat, failed streams, unanswered reading, section summaries, and report planner calls; fixed dashboard input double-counting in `ChatMessageRepository` and `AdminService`. |
| `A18` | P2 | Fixed | Added atomic per-user in-flight `TokenQuotaService.reserveQuota(...)` wired into `ChatService.sendMessage` and `ChatApiController.streamMessage` to prevent concurrent turns from exceeding remaining daily/monthly budgets. |
| `A19` | P2 | Fixed | `PublicChatService` adds a `generation` counter to `AnonymousSession`, acquires the `answering` lock before snapshotting history, discards stale post-reset history writes while charging usage, protects active sessions from eviction, and removes the `+200` prompt grace overshoot. |
| `A20` | P2 | Fixed | `ChatAttachmentRepository.sumAllPhysicalBytesForOwner` and `ChatAttachmentService.requireRoom` enforce a `2x` physical storage ceiling including archived sessions. |
| `A21` | P2 | Fixed | `ChatService.useOrganizationalRag` returns `false` unconditionally for `RetrievalMode.ATTACHMENTS_ONLY` even when no ready inline files are present. |
| `A22` | P2 | Fixed | `ReportAnswerService.answer` resolves `CHAT_VIEW_CITATIONS` per bot before calling `ReportPlanner.choose` and masks hidden titles as opaque `"Report #<id>"` labels. |
| `A23` | P2 | Fixed | `AnalysisPlanner` collects all requested numeric operations (`SUM`, `AVG`, `MIN`, `MAX`), splits multi-condition filters cleanly with rightmost-column matching before each operator, and `SpreadsheetCalculator.absorb` accumulates each numeric column at most once per row. |
| `A24` | P2 | Fixed | `SpreadsheetAnalysisService.export` reads bytes once into memory, verifies actual SHA-256 against `snapshotSha`, and samples/calculates/exports from that immutable copy. |
| `A25` | P2 | Fixed | Added `chatbot_members.version` (`V19`), column-targeted `updateMemberLimitOnly` (never overwriting `access_enabled`), and atomic SQL toggle in `ChatbotAccessRepository` / `ChatbotAccessService`. |
| `A26` | P2 | Fixed | Trimmed username before duplicate checks in `UserService.createUser` and added database-enforced unique `canonical_username` and `canonical_email` columns (`V19`). |
| `A27` | P2 | Fixed | `UserExcelImportService` indexes departments (including full hierarchy path) and roles into multi-value maps and rejects ambiguous aliases with conflict details instead of first-match guessing. |
| `A28` | P2 | Fixed | `AccessRequestService.approveAndResolveMobile` revalidates registration enabled, active `registrationOpen` bot, and `otp.isMobileLoginEnabled()` inside the approval transaction. |
| `A29` | P2 | Fixed | Persisted `knowledge_documents.external_tags` (`V19`) in `ExternalVectorIngestionService` and preserved them in `KnowledgeDocumentService.buildScopeMetadata` across reindexing and enable/disable toggles. |
| `A30` | P2 | Fixed | `ExternalVectorIngestionService` enforces a 50 MB decoded Base64 ceiling before decoding, a 10M aggregate text cap, per-chunk metadata caps, and a bounded `Semaphore(4)` concurrency limit. |
| `A31` | P2 | Fixed | Applied SQL `LIMIT 30` in `ChatSessionRepository.searchUserSessions` and loaded only the last 2 messages (`findLastNBySession`) during regeneration in `ChatService.prepareStreamingTurn`. |
| `A32` | P2 | Fixed | `WholeDocumentReader.read` checks tabular file extensions from citations before materializing all chunks from the database. |
| `A33` | P2 | Fixed | `DocumentValidityService` inspects `restricted_audience` so a restricted revision does not automatically supersede an unrestricted older revision. |
| `A34` | P2 | Fixed | `ChatApiController.sendMessage` and `streamMessage` validate and await attachment extraction before acquiring a `ChatCapacity` model slot so delayed Tika OCR never blocks text-only turns. |
| `A35` | P2 | Fixed | `AdminService.saveChatBotWithAccess` saves chatbot settings together with further departments and managers in one atomic transaction with post-commit cache eviction. |
| `A36` | P2 | Fixed | `ReportDatabase.Totals` rejects missing or duplicate column aliases and tracks non-null value counts so all-null columns are distinguished from `0`; `ReportAnswerService` propagates unavailable totals to the prompt. |
| `A37` | P3 | Fixed | `ChatApiController.retryAnalysisReport` requires CSRF-protected `POST` (rejecting `GET` with 405); `ExternalRagApiController.ingestJson` returns HTTP `202 Accepted` for `QUEUED` documents matching multipart ingestion. |
| `A38` | P3 | Fixed | Backup rotation in `deploy/backup/backup.sh` and `backup.ps1` verifies the complete directory inventory and `SHA256SUMS` ownership marker before deleting any file, leaving annotated folders untouched. |
| `A39` | P3 | Fixed | Configured `maven-dependency-plugin:properties` and `maven-surefire-plugin` `<argLine>-javaagent:${org.mockito:mockito-core:jar} -Xshare:off</argLine>` in `pom.xml` so offline Java 25 test runs never stall on dynamic agent attach. |

The review traced authentication, group and department permissions, document publication and search, public and private chat, reports, attachments, database migrations, the browser clients, deployment and recovery scripts. The evidence below describes source behavior and conditional failure scenarios. It does not establish that a production incident occurred. No production data, live identity provider, model, webhook or backup was exercised. Performance entries describe work that grows with data or concurrency, without claiming measured production latency. Dependency advisories and live infrastructure settings were outside this offline review.

**Verification.** The offline Maven wrapper run stalled during dynamic JVM attachment. A second run with the cached Mockito 5.24.0 JAR explicitly loaded as a test JVM agent completed successfully on Java 25. Maven reported 618 tests, 608 passed, 10 skipped, no failures or errors. The skips were eight PostgreSQL retrieval tests and one S3 test requiring Docker, plus one test requiring a missing local workbook. The first stalled run was stopped. H2 and mocks cannot establish PostgreSQL locking behavior, real file recovery or throughput. The checks listed below are proposed regression tests.

**How to prioritize.** Severity describes the consequence when the condition holds. Priority also accounts for exposure, prerequisites and reversibility. P0 blocks use of the affected feature or an unsafe deployment. P1 belongs in the next corrective release. P2 should follow in the next maintenance cycle. P3 covers lower impact corrections. Java references use class names under `src/main/java` or `src/test/java`. Resource paths are relative to `src/main/resources` unless specified. Line numbers refer to the baseline.

| Priority | Findings | First action |
|---|---|---|
| P0 | A01-A03 | Isolate public retrieval, prevent partial access changes and secure bootstrap before exposure |
| P1 | A04-A17 | Correct authorization, recovery, accounting and concurrent writes |
| P2 | A18-A36 | Fix inconsistent data, deployment risks and expensive request paths |
| P3 | A37-A39 | Correct API semantics, retention housekeeping and test reliability |

### P0 - Before exposure

#### A01 [Critical] Shared tags defeat explicit public document assignment and restricted audiences

**Evidence.** `KnowledgeDocumentService.java:1065-1094`, `ScopedVectorSearch.java:56-67`, `LlmService.java:763-769,1125-1155`, `ChatbotAccessRepository.java:411-421,508-509`, `ChatbotAccessService.java:321-360`, `PublicChatService.java:294-302`.

**When and impact.** Native indexing copies the assigned bots' filter tags into each scoped passage. Both the public SQL and final Java check accept a matching tag even when the explicit assignment names a different bot. Audience resolution only considers global or directly linked documents. If no restricted document is visible to that query, it returns an unrestricted sentinel. An internal file, even one restricted to named users, can therefore supply text to an anonymous answer on a published bot with an overlapping tag. Hidden citations do not protect passage content. The same mismatch affects internal audiences. Public chat is off by default.

**Change and check.** Keep affected bots unpublished until reconciled. Require a live explicit assignment and an unrestricted audience for every public passage. Make the relational document authoritative for managed files in all search paths. Isolate legacy tag matching to the intended internal corpus. Check two bots with overlapping tags, a restricted file belonging only to one, and both empty and nonempty audience lists on the other. Check lexical, vector, neighbor and whole-document results, including the actual model input.

#### A02 [High] Document scope can commit before audience validation fails

**Evidence.** `DocumentAdminController.java:380-410`, `KnowledgeDocumentService.java:402-449,562-580`, `ChatbotAccessService.java:623-642`, `DocumentIndexService.java:150-158`.

**When and impact.** The assignment handler commits category changes, then publishes assignments and live vector metadata, then validates and saves the audience in separate service transactions. A misspelled username or empty restricted audience raises an error after the new scope is live. A formerly unrestricted file can remain readable by the newly added audience. Even successful requests expose an intermediate state.

**Change and check.** Validate the full desired state first. Lock the document once and commit categories, assignments, audience and vector metadata together. Publish one post-commit event. Verify invalid users, missing roles, database failures and concurrent readers leave either the old state or the complete new state. Review failed assignment changes against current assignments.

#### A03 [Critical] Known administrator credentials can be restored by startup

**Evidence.** `DataInitializer.java:37-54`, `deploy/docker/db/docker-compose.yml:23-27`, `deploy/docker/app/docker-compose.yml:56-59` and `deploy/docker/app-tika/docker-compose.yml:43-46`.

**When and impact.** On any startup where the exact seed username is missing, the initializer creates a full administrator with a constant password and logs it. Retiring the account can silently recreate it on restart. Separately, a database deployment without overrides publishes the database port and uses predictable credentials. These are configuration-dependent risks. The deployment guide's instructions do not enforce rotation.

**Change and check.** Require a unique one-time bootstrap secret from a protected local source on a new installation, enforce first-use rotation and store a durable bootstrap marker. Never print secrets. Require explicit database credentials, use a dedicated application role and restrict database reachability. Verify first boot, restart after account retirement, missing settings and log redaction. Rotate any credentials still using defaults.

### P1 - Next corrective release

#### A04 [High] History can be rendered under a different bot's permissions

**Evidence.** `ChatController.java:82-117`, `ChatService.java:214-223,369-374,528-549,567-595,954-977`, `ChatSessionRepository.java:32-37,115-127`.

**When and impact.** The page validates the selected bot and separately loads an owned session. It passes the selected bot to citation filtering even when the stored session belongs to another bot. A person with different grants across bots can see otherwise concealed source names, locations and snippets from their own history. Search and reply export also rely on ownership without checking current bot access. This finding does not imply access to another user's session.

**Change and check.** Resolve one authorized session by owner, active state and actual bot. Reject route mismatches before loading messages. Apply the same current-access decision to search, exports and saved citations, or define an explicit separate historical access policy. Test a manager with regular rights on a second bot and repeat after blocking that membership.

#### A05 [High] Archive isolation stops at the listing in several paths

**Evidence.** `AnalysisSnapshotRepository.java:12-14`, `AnalysisReportRepository.java:12-16`, `SpreadsheetAnalysisService.java:152-179,197-206`, `AnalysisReportService.java:93-136,280-287`, `AccessAndSettingsAdminController.java:460-516`, `ChatAttachmentService.java:425-448`.

**When and impact.** Saved analysis exports and retries resolve the owner without excluding an archived session. A previously issued link can still return a deleted conversation's spreadsheet or report until purge. The first synchronous calculation may also have a null snapshot session, so its attachment's session matters. Delegated file managers see filtered rows but global totals, and an earlier open listing still allows deletion by ID after archiving. That can destroy archived files and dependent analyses.

**Change and check.** Apply archive rules in the query and again under lock for destructive actions. Check the underlying attachment's session, backfill valid missing associations and filter totals consistently. Separate retention jobs from human actors. Archive an active conversation and check old links, single and bulk deletion, totals, full administrator access and eventual purge.

#### A06 [High] Account delegation checks omit data access granted by assignments

**Evidence.** `UserService.java:167-169,211-220,235-243,294-301,438-462`, `ChatbotDelegationService.java:135-137`, `ChatbotAccessRepository.java:92-94,425-440`, `UserExcelImportService.java:163-165`.

**When and impact.** The grant comparison uses permission constants and management grants. It does not compare the departments, role-based bot access or restricted document audiences the assignment carries. A custom role with ordinary chat permissions can carry access to sensitive documents. A delegated account editor can assign departments outside their own scope, including on an otherwise eligible self-edit. The same distinction matters for import and password resets on users with independent data grants.

**Change and check.** Define the delegable data scope explicitly. Restrict changes outside it and self-expansion to full administrators. Compare effective access including memberships, audiences, role limits and descendant departments before account creation, updates, resets and import. Test equal permission sets with disjoint document access. Preserve authorized enterprise-wide provisioning via an explicit grant.

#### A07 [High] Pending OTP challenges and established sessions can outlive sign-in policy changes

**Evidence.** `UserService.java:256-290,324-335,368-375`, `OtpAuthService.java:231-254,277-327,359-387`, `CurrentAccessFilter.java:71-95`, `UserPrincipal.java:28-49`.

**When and impact.** Updates cancel challenges on contact changes. A password reset, OTP mode change or login type change alone leaves earlier challenges in place. Verification checks account status and the deployment's mobile switch but does not bind the proof to the original account policy. The session filter compares password and login type but has no OTP mode or account security version. Enabling a second step alone leaves existing sessions authenticated. An asynchronous issue operation may also complete after cancellation.

**Change and check.** Increment a security version atomically on relevant changes. Bind challenges and principals to that version, check it on issue, resend, completion and request refresh, and invalidate pending challenges. Test changes between issue and verification, queued delivery, disable/re-enable and existing sessions. Preserve the deliberate renewal of the password-changing session.

#### A08 [High] Webhook signing silently disappears when a configured secret becomes unreadable

**Evidence.** `AppSettingService.java:318-337,447-486`, `OtpWebhookClient.java:121-158`.

**When and impact.** Failure to persist the local OTP key produces an in-memory key. After restart or a restore missing that key, decryption failure leaves a blank secret while the webhook stays enabled. Dispatch then sends the code and contact data without the configured signature. A strict receiver refuses delivery and users lose access. A permissive receiver loses message authentication.

**Change and check.** Distinguish intentionally unsigned, signed and unusable configurations. Refuse dispatch in the unusable state and alert administrators without exposing secrets. Require durable key storage before saving settings. Test read-only storage, restart and restore with correct and missing keys. Verify no outbound call occurs after decryption failure.

#### A09 [High] The external ingestion interface mixes session and key authentication and grants repository-wide deletion

**Evidence.** `SecurityConfig.java:171-174,289-291`, `ApiKeyAuthenticationFilter.java:49-69`, `ExternalRagApiController.java:55-81,114-143`, `ExternalVectorIngestionService.java:343-393`.

**When and impact.** When enabled, this CSRF-exempt interface accepts an existing administrator or key-manager session. The filter only tries a key when no authentication exists. Cookie-authenticated writes therefore lack the application's normal form protection. Browser cookie policy affects reachability. In addition, all API keys have the same capabilities. Listing and deletion do not distinguish native documents, another integration's records or restricted scopes. An integration mistake can permanently remove unrelated knowledge and files.

**Change and check.** Use a stateless, key-only filter chain, or keep cookie operations on separate CSRF-protected routes. Give each integration explicit read, write, delete and bot scopes. Store provenance and reserve global administration for a distinct privileged operation. Verify a session alone cannot write, an ingestion-only integration cannot delete, and cross-owner and native records remain protected.

#### A10 [High] Model credentials can follow an endpoint change

**Evidence.** `AdminController.java:435-446`, `LlmService.java:653-684`, `AppConfig.java:204-222`, `ModelKeyCipher.java:29-40,61-88`, `application.properties:98`. Follow-up to SEC-01 and SEC-09.

**When and impact.** Editing a bot with a blank key field preserves its previous key even when the model address changes. The same-server guard only controls fallback to the global key. An operator migrating between internal servers can send the previous service's credential to the replacement. The embedding client separately inherits the chat key for a distinct embedding endpoint when its own key is blank. The shipped model-key encryption fallback is public, and an explicitly blank application key allows plaintext storage.

**Change and check.** Bind credentials to a normalized destination and require explicit re-entry or removal on destination change. Allow cross-service sharing only by explicit configuration. Require a protected deployment key when storing model credentials and provide a tested rotation path for existing values. Check header presence with two local mock servers, both supported authorization schemes and a restore with the wrong key.

#### A11 [High] Private OCR text can enter evidence without the bot-specific permission

**Evidence.** `ChatAttachmentPolicyService.java:49-83`, `ChatAttachmentService.java:305-318,508-539,684-708`, `AttachmentCorpus.java:61-85,105-122`, `AttachmentRetrievalService.java:83-114,128-166`.

**When and impact.** Pixel delivery uses a per-bot policy. Inline text uses the user's global policy instead. A department manager with image upload rights elsewhere may carry OCR rights from their own department into that other bot. In the oversized path the private passage index includes extracted image text and selection checks readiness and ownership without checking OCR permission. Withholding the thumbnail or raw image does not withhold that text.

**Change and check.** Resolve one policy for the actual bot and apply it before assembling text, selecting passages, generating summaries or sending media. Exclude image-derived passages when OCR use is denied. Test image-only and mixed uploads, small and oversized input, and a role change after upload with a recording model stub.

#### A12 [High] Failed regeneration can replace a complete reply with a fragment

**Evidence.** `ChatApiController.java:330-394`, `ChatService.java:405-427,432-445`, `ChatStream.java:82-101`, `static/js/pages/chat.js:377-426`. Reopens part of DUR-02.

**When and impact.** The server finalizes any nonempty buffer before checking connection failure or generation failure. Finalization deletes the previous reply. After one delta, a timeout, filtered or truncated completion, or cancellation can therefore destroy a complete earlier answer. The browser removes the old row on the first delta. The repetition guard also stops generation without recording a failure category.

**Change and check.** Persist completion status, distinguish cancellation from normal completion and replace only on confirmed success in one transaction. Keep partial drafts and usage separately. Remove the old browser row only after a committed completion event. Check every termination type after one delta and verify history after reload, including old citations and feedback.

#### A13 [High] A rejected or failed turn can leave committed messages and claimed files

**Evidence.** `ChatApiController.java:135-149,199-224,251-260`, `ChatService.java:343-354,391-427`, `ChatAttachmentService.java:628-665,736-758`, `static/js/pages/chat.js:354-373`.

**When and impact.** Streaming persists the prompt and claims files before waiting for extraction. If extraction fails or times out, the browser treats the rejection as an untouched draft. A new session may already exist without a returned ID, the file is bound and a retry can fail or repeat the question. Synchronous chat instead commits both messages before binding, so a failed bind returns an error after a successful answer. A synchronous first calculation also saves a snapshot before a session ID exists, leaving later session-based follow-ups unable to locate it.

**Change and check.** Perform slow readiness checks before committing, reserve drafts atomically, and use an idempotent turn ID with pending, completed and failed states. Commit the intended bindings and associated snapshot references together. Return recoverable state to the UI. Test timeout, unavailable storage, failed binding, lost acknowledgement and same-ID retry on both APIs.

#### A14 [High] Binding and abandoned-draft removal race with each other

**Evidence.** `AttachmentRetentionService.java:61-78`, `ChatAttachmentRepository.java:50-56,141-142`, `ChatAttachmentService.java:437-448,736-758,806-833`, `ChatAttachment.java:20-78`, `ChatCapacity.java:43-78`.

**When and impact.** Cleanup lists unbound IDs and later deletes each by ID without rechecking that it is still an old draft. A just-bound file can disappear from a live conversation. Two different sessions can also both see an unbound draft and update it because reservation is per conversation and the attachment has no version or conditional claim. The upload owner lock does not cover these writes.

**Change and check.** Lock attachments in stable order for claim, extraction state transitions and cleanup, or use conditional updates and verify affected counts. Recheck owner, state, expiry and null session inside the deleting transaction. Delete bytes only for a committed deletion. Run simultaneous claims and a cleanup paused between selection and deletion on PostgreSQL.

#### A15 [High] A successful backup can contain references to missing files

**Evidence.** `deploy/backup/backup.sh:29-47`, `deploy/backup/backup.ps1:36-55`, `deploy/backup/common.ps1:81-92`, `deploy/backup/restore.sh:19-36`, `deploy/backup/README.md:3,70-80,102`.

**When and impact.** The live database dump precedes the file copy. A user deletion, purge or retention job in between can remove a blob referenced by the dump. Linux accepts tar exit status 1 and Windows skips a disappeared file. Checksums cover the resulting archives, so the set can pass validation yet restore broken references. S3 objects require a separate backup as already documented.

**Change and check.** Coordinate a write pause including workers, or pin immutable blob versions and defer physical deletion through the snapshot window. Include an inventory of referenced keys, versions, sizes and digests. Reject incomplete sets before rotation. Restore into an isolated database and folder or bucket, verify every reference, and exercise a deletion during backup. Preserve the previous known-good set.

#### A16 [High] File deletion after commit has no durable retry

**Evidence.** `AfterCommit.java:17-27`, `DocumentStorageService.java:175-195`, `ChatAttachmentService.java:437-448,795-803`, `KnowledgeDocumentService.java:509-520`. Follow-up to DUR-01.

**When and impact.** Deferral protects rollback, but a crash after database commit or an unavailable backend leaves bytes behind. The callback catches errors and logs a warning. The source record is gone, so normal retention cannot rediscover the key. Private content can outlive its deletion period and consume storage indefinitely.

**Change and check.** Record a deletion task in the same transaction, dispatch it after commit, retry idempotently and monitor age and failures. Reconcile existing orphans in a dry run with safeguards for pending uploads and backups. Test rollback, process restart, duplicate delivery, missing object and temporary S3 failure.

#### A17 [High] Quota history is mutable and several model calls have no usage record

**Evidence.** `ChatMessageRepository.java:44-67`, `ChatService.java:435-467,645-695,921-945,1002-1018`, `TokenQuotaService.java:80-104`, `ReportPlanner.java:71-74`, `ChatApiController.java:312-315,373-380`. Follow-up to DUR-02 and DUR-03.

**When and impact.** The quota sums surviving assistant rows. Hard deletion or purge removes usage within the accounting window. Regenerating a reply from yesterday removes that day's usage from the monthly total. Same-day regeneration folds earlier output into input. Planner calls and private section summaries are absent from the estimate, and a failed citation write can skip already completed reading. Conversely, dashboard input sums include both the user message and the assistant prompt estimate. These figures cannot reliably reconcile.

**Change and check.** Keep an append-only, content-free usage ledger by user, bot, turn, call and timestamp. Record provider usage or a labeled estimate for every attempt, including cancellations, and aggregate the dashboard and quotas from that ledger. Verify midnight, hard deletion, early purge, regeneration, multiple summaries and retries with known counts. Retain accounting according to a separate privacy policy.

### P2 - Maintenance cycle

#### A18 [Medium] Quota checks admit work without reserving the remaining budget

**Evidence.** `TokenQuotaService.java:80-104`, `PublicChatService.java:240-311,336-382`, `ChatCapacity.java:43-55`.

**When and impact.** Several turns can see the same unused allowance before any finishes. Even one large turn can exceed a nearly exhausted daily budget. The public session comparison allows 200 extra estimated input tokens and does not reserve the possible output. Daily increments are atomic after completion, but admission is separate. A concurrency cap only limits simultaneous calls.

**Change and check.** Reserve prompt plus bounded output and intermediate work atomically against applicable limits. Reconcile actual usage, release unused reservations and expire abandoned ones. Run simultaneous turns in different sessions with one turn of budget remaining and repeat across midnight.

#### A19 [Medium] Public reset can be undone by a late completion and eviction can discard usage

**Evidence.** `PublicChatService.java:54-79,175-194,263-291,340-356,500-512`, `PublicChatController.java:158-171,218-229`.

**When and impact.** Reset clears history while an older turn can still append its question and reply, restoring context the visitor cleared. Preparation snapshots history before obtaining the answering flag. LRU eviction and idle expiry also discard the token count and can remove a busy session. Completion recreates missing state with a fresh counter.

**Change and check.** Give history a generation number, atomically acquire the turn before reading it, and reject stale history writes after reset while still charging usage. Keep quota counters for the intended session lifetime separately from evictable history. Test reset during generation, concurrent completion and eviction with a small configured capacity.

#### A20 [Medium] Archiving frees the upload allowance while retaining the bytes

**Evidence.** `ChatAttachmentRepository.java:105-111`, `ChatAttachmentService.java:210-218`, `ChatService.java:649-667`, `ChatArchiveRetentionService.java:48-56`.

**When and impact.** The storage sum excludes archived conversations. Soft deletion retains their physical files for the configured period, possibly indefinitely. Repeated ordinary upload and archive cycles can grow storage far beyond the advertised per-user allowance, even with one application instance.

**Change and check.** Track physical usage separately from active-workspace usage. Include archives and pending deletions in a capacity budget, set operational alerts and show the two totals distinctly. Verify the budget after soft delete, failed byte deletion and successful purge.

#### A21 [Medium] Attachment-only requests can use organizational documents

**Evidence.** `RetrievalMode.java:30-38`, `ChatService.java:823-845,895-900`, `ChatAttachmentService.java:508-539`, `templates/chat/index.html:343-344`.

**When and impact.** With no selected IDs or ready inline text, the no-files branch returns the bot's RAG flag even for attachment-only mode. This can happen on a follow-up when the previous file is unavailable. The answer can come from the organization's corpus despite the user's source choice. Also, inline assembly adds all active session files whereas oversized retrieval narrows to requested files in this mode.

**Change and check.** Honor the explicit mode first and use one file selection rule across retrieval sizes. Give an actionable no-readable-file response. Test empty, expired, pending and multiple files and verify that organizational search and reporting receive no call in attachment-only mode.

#### A22 [Medium] Hidden report names still reach the planning model

**Evidence.** `ReportAnswerService.java:70-102,141-143`, `ReportPlanner.java:71-74,110-149`, `README.md:368`.

**When and impact.** Planning sends real titles and descriptions of shortlisted permitted reports before evaluating the per-bot citation permission. Concealment applies to the later answer, so the planning endpoint still receives internal names even on an unrelated question. This concerns model input for otherwise authorized reports.

**Change and check.** Determine visibility before constructing options. Use opaque IDs and approved routing descriptions for hidden reports. Inspect all model calls with a distinctive internal title and verify that users without citation rights never send it in planning or generation.

#### A23 [Medium] Spreadsheet requests can silently lose conditions or measures

**Evidence.** `AnalysisPlanner.java:54-75,178-198,239-296`, `SpreadsheetCalculator.java:207-244`, `SpreadsheetAnalysisService.java:277-308`.

**When and impact.** The planner chooses one numeric operation by precedence and returns after the first matching ordinary filter operator. A request for sum and average can yield only the average. Two equality conditions can become one comparison with the rest of the sentence as its value, producing an apparently verified zero. Simply enabling multiple measures would also update one shared column bucket repeatedly.

**Change and check.** Parse all requested operations and predicates or ask for clarification when only part is supported. Show the accepted filters. Accumulate each numeric column once per row. Use a known workbook with multiple predicates, repeated measures and a legitimate zero, and compare chat, saved snapshots and exports.

#### A24 [Medium] Spreadsheet export compares stored digests without verifying the bytes read

**Evidence.** `SpreadsheetAnalysisService.java:111-136,152-181,246-267`, `SpreadsheetCalculator.java:87-112`.

**When and impact.** Export compares the attachment's database digest with the snapshot's digest, then reopens the object for sampling, calculation and workbook output. Reconciliation checks input and excluded counts and grand totals. A changed or incorrectly restored object can move values between groups without changing any of those checks. The file delivered can disagree with the original analysis.

**Change and check.** Read one immutable version or bounded local copy, hash its actual bytes and validate against the saved digest before calculation and export. Reconcile grouped results and truncation flags where applicable. Swap group labels while keeping totals constant and require a refusal.

#### A25 [Medium] Concurrent edits can undo a member block or lose category changes

**Evidence.** `ChatbotAccessService.java:488-514`, `ChatbotAccessRepository.java:297-321`, `KnowledgeDocumentService.java:563-584`.

**When and impact.** Limit editing reads the enabled flag, then writes that old flag back along with the new limit. A block committed between those operations can be lost. Two toggles also calculate their target from a prior read. Category additions read and replace a complete set, so simultaneous changes can lose a category and alter document access.

**Change and check.** Update only the intended columns, use explicit enable or disable commands, and lock or version each membership and category set. Use idempotent link changes. Test concurrent limit editing and blocking, two category additions and a stale edit. Confirm the final effective permissions as well as HTTP success.

#### A26 [Medium] Identity and pending-request uniqueness depend on prior reads

**Evidence.** `UserService.java:175-202,339-353,465-470`, `AccessRequestService.java:135-141,287-302`, `ChatbotAccessRepository.java:618-633`, `V1__relational_schema.sql:18-25`, `V13__chatbot_access.sql:67-86`, `V16__enterprise_access_registration_tickets.sql:22-25`. Follow-up to VAL-03.

**When and impact.** Username checks run before trimming. On ordinary case-sensitive PostgreSQL the database enforces exact username uniqueness only. Email and pending requests have ordinary indexes. Concurrent administrators, imports or registrations can pass the same precheck. Case-insensitive lookups can then become ambiguous, duplicate emails can be committed and duplicate pending rows can consume the queue. The mobile unique index and review row lock solve different problems.

**Change and check.** Normalize before checking. Inventory conflicts before adding database uniqueness on canonical username and nonblank email and pending-only uniqueness per bot and applicant. Preserve repeat-request behavior on a constraint conflict. Serialize pending-cap admission if the cap must be strict. Test case, whitespace and simultaneous writes against PostgreSQL.

#### A27 [Medium] Excel import can silently choose the wrong department or role

**Evidence.** `UserExcelImportService.java:155-169,252-310`.

**When and impact.** Department names and English aliases, role names, shortened names and display names are flattened into maps with first-match semantics. Two branches with the same leaf name or overlapping aliases resolve according to repository iteration order. A valid import can assign the wrong access and be counted as successful.

**Change and check.** Accept stable department codes or full paths and canonical role names. Keep all candidates for ambiguous aliases, reject ambiguous rows and identify the conflicting choices. Test duplicate leaf names, localized aliases and reversed input order. Confirm that failed rows create no accounts.

#### A28 [Medium] Pending public requests can create accounts unable to sign in

**Evidence.** `RegistrationController.java:37-63`, `AccessAdminController.java:120-143`, `AccessRequestService.java:71-78,183-202,262-284`.

**When and impact.** A public form requires registration and mobile sign-in. Review of an older pending request only checks reviewer rights and request status. If the deployment disables registration or mobile sign-in or closes the bot before approval, the reviewer can still create an OTP-only account with a random password and send an activation notice. The account may have no usable sign-in route.

**Change and check.** Revalidate the applicable policy and bot state in the approval transaction. Define separately whether already signed-in applicants can be processed while public registration is closed. Keep incompatible requests pending with a clear reason. Test each switch between submission and approval and ensure no account, grant or notification is created on refusal.

#### A29 [Medium] External tag assignments disappear during queued indexing and scope refresh

**Evidence.** `ExternalVectorIngestionService.java:132-134,245-258,272-290,432-471`, `KnowledgeDocumentService.java:528-536,771-788,1065-1095`, `DocumentIndexService.java:150-158`.

**When and impact.** The API accepts a tag-only scope. Extra tags go directly into precomputed chunks, but the file-only branch stores just the bot links and global flag. Later indexing rebuilds tags solely from linked bots. A tag-only file can become indexed with no usable assignment. Disabling and re-enabling or reindexing an existing file can also erase extra tags. The first response can describe an assignment that never survives.

**Change and check.** Persist the approved internal scope or resolve it to stable bot IDs at ingestion. Reject unsupported combinations before storing a file. Keep A01's explicit public rule. Compare the immediate response, later lookup, live metadata and authorized search after reindex and disable/enable for all ingestion formats.

#### A30 [Medium] External input limits apply too late and omit aggregate sizes

**Evidence.** `ExternalDocumentIngestRequest.java:21-73`, `ExternalRagApiController.java:55-79,95-102`, `ExternalVectorIngestionService.java:70-72,118-150,169-212`, `application.properties:240-241`. Follow-up to VAL-01.

**When and impact.** The controller materializes the request before service-level validation. The service limits individual chunks and their count but lacks an explicit decoded-file size check before Base64 decoding, a total text budget and a metadata budget. Ordinary JSON and multipart requests have different upstream limits. Large permitted batches can hold strings, decoded bytes and boxed vectors concurrently. Actual limits also depend on the parser and proxy.

**Change and check.** Apply a consistent transport byte ceiling and enforce decoded bytes while streaming. Bound aggregate text, metadata and vector work before embedding. Add ingestion concurrency limits with explicit size errors. Check direct and proxied requests at each boundary and verify that rejection occurs before storage or model calls.

#### A31 [Medium] History search and rendering scale with the full account history

**Evidence.** `ChatSessionRepository.java:24-33,115-127`, `ChatService.java:198-223,405-412,528-549`, `ChatController.java:92-104`, `ChatbotAccessService.java:157-174,225-236`.

**When and impact.** Search joins message bodies and materializes all matches before Java keeps 30. The page loads all sessions and messages, and regeneration loads the full transcript to inspect its last two entries. For messages with citations the per-bot permission path can repeat management queries, including full department and bot reads. Long histories increase database work, response size and heap use.

**Change and check.** Page stable projections by timestamp and ID, apply the search limit in SQL, fetch the last two messages for regeneration and resolve capabilities once per request. Measure SQL count, heap, response bytes and latency at increasing history sizes. Verify tied timestamps, pinned order, membership changes and archive filtering.

#### A32 [Medium] Retrieval work grows with unrelated documents

**Evidence.** `RagTextRepository.java:32-36,62-80,170-195`, `ChatbotAccessService.java:321-360`, `ScopedVectorSearch.java:173-189`, `WholeDocumentReader.java:95-113`.

**When and impact.** Keyword queries rank matching passages across scopes, then deserialize and filter them until enough permitted results exist. A single restricted document can also cause all allowed IDs to be loaded and expanded into SQL text. Whole-document reading materializes all chunks before checking whether the source is tabular. Indexes on folded text do not bound this remaining work.

**Change and check.** Apply indexed permission and validity predicates before ranking. Use stable joins or bound sets, retain the final authorization check and reject unsuitable types before loading full contents. Compare query plans, rows examined, bytes fetched and recall for a small authorized subset of a large corpus. Never impose a pre-authorization top-K cutoff.

#### A33 [Medium] Document validity reconciliation can hide all usable revisions and delay writes

**Evidence.** `DocumentValidityService.java:73-115,123-159`, `KnowledgeDocumentService.java:588-600`, `ChatbotAccessService.java:623-642`.

**When and impact.** Coverage compares bot assignments and global flags. It ignores audience and member-specific limits. A newer restricted revision can retire the older one for everybody, leaving some readers without any current revision. A global replacement linked to a public bot can also be counted as covering that bot even though public retrieval rejects global chunks. Each change runs a synchronized full-catalog reconciliation after commit, so bulk changes repeat scans and can delay request completion.

**Change and check.** Define the intended result for readers who lose access to a newer revision. Never automatically serve obsolete guidance as current. Alert on coverage gaps, apply the same public rule as search and recompute affected revision families after audience and bot changes. Coalesce events in bounded jobs. Check restricted replacements, public/global combinations, manual locks and bulk publication.

#### A34 [Medium] The single extraction worker can tie up chat capacity

**Evidence.** `TikaWorkQueue.java:23-26,40-63`, `ChatAttachmentExtractionService.java:122-164`, `ChatAttachmentService.java:628-665`, `ChatApiController.java:131-145,193-225`, `application.properties:224,256-258`. Remaining part of PERF-05.

**When and impact.** One worker services long organizational OCR jobs and private files. A private drain reads the queued set and processes it sequentially. Meanwhile both chat paths can reserve model capacity and poll attachment rows every 400 ms for up to 45 seconds before generation begins. A slow extraction can delay unrelated text-only turns.

**Change and check.** Return a pending status before reserving a model slot and resume from a durable turn when ready. Bound drain batches and schedule fairly across workloads while respecting Tika's concurrency limit. Simulate delayed OCR and verify that text-only chat remains available and database polling stays bounded.

#### A35 [Medium] Bot configuration can change even when its access update fails

**Evidence.** `AdminController.java:424-454`, `AdminService.java:167-186`, `ChatbotAccessService.java:374-390`.

**When and impact.** The controller deliberately commits bot settings before validating manager names and further departments. If that later step fails, the page reports an error while the new department, public status or endpoint can be active with the former managers. A planned removal can therefore remain incomplete during a transfer.

**Change and check.** Treat a transfer or publication and its access list as one validated operation. Publish cache invalidation after commit. If retaining partial saves is a product requirement, save an inactive draft and display the exact pending access changes. Check a department transfer with an unknown manager and assert that previous rights cannot carry into an active new scope.

#### A36 [Medium] Report totals can be ambiguous or appear complete when a requested total is missing

**Evidence.** `ReportDatabase.java:250-277,281-301,363-366`, `ReportAnswerService.java:134-143,165-186,190-214`.

**When and impact.** Total columns resolve to the first case-insensitive match after label cleaning. Duplicate aliases can select the wrong numeric column. Missing or nonnumeric totals are logged and dropped, while a non-null summary can still cause the model to be told the figures are complete. An entirely null measure starts and stays at zero.

**Change and check.** Require unique result aliases and unambiguous numeric totals at trial and execution. Track valid values separately from the sum and distinguish unavailable, all-null and genuine zero. Propagate per-column status to the prompt and the displayed table. Test duplicate aliases, missing columns, mixed types, nulls and scan-limit truncation.

### P3 - Lower impact corrections

#### A37 [Low] Retry changes state on GET and queued API responses disagree

**Evidence.** `ChatApiController.java:505-522`, `AnalysisReportService.java:117-136,187-210`, `ExternalRagApiController.java:78-81,95-103`. Follow-up to ARCH-03.

**When and impact.** Opening a retry link can perform rendering and persist report state. Link preview or automatic navigation can trigger unintended work. Separately, a queued file receives HTTP 202 via multipart and HTTP 201 via JSON, encouraging clients to assume different readiness semantics.

**Change and check.** Use a CSRF-protected POST for retry with a read-only status page. Return consistent status and polling information for asynchronous ingestion. Verify GET has no side effects and equivalent payloads have identical lifecycle responses.

#### A38 [Low] Backup rotation can partially erase a folder that the guide says will be kept

**Evidence.** `deploy/backup/backup.sh` and `backup.ps1` retention loops, `deploy/backup/README.md:104`.

**When and impact.** The scripts recognize expired timestamp-named directories and delete known archive filenames before checking whether other entries remain. A manually annotated backup can retain only the notes while the dump and data archive disappear. The guide says folders containing extra files are excluded.

**Change and check.** Verify the complete directory inventory and a backup ownership marker before removing any file. Skip unexpected entries and report them. Use disposable fixtures for primary and secondary copies, partial runs, extra files and unrecognized timestamp directories.

#### A39 [Low] Offline test success depends on local JVM attachment and optional infrastructure

**Evidence.** `pom.xml`, `PostgresRetrievalTest.java:79-83`, `S3SeaweedStoreTest.java:40-56`, `TabularTableTest.java:92`, `RagEvaluationRunnerTest.java:314` and the run recorded above.

**When and impact.** Dynamic attachment stalled in this restricted Windows environment. A successful build with explicit agent loading skipped database and object-store integration checks. Live-corpus evaluation is opt-in. A green local run can leave the production-specific risks in this review untested.

**Change and check.** Configure the test JVM to load the matching cached Mockito agent at startup. Provide a separate required offline integration job with preloaded images, isolated storage and synthetic workbook fixtures. Fail that job when required suites are absent or skipped. Verify on a network-disabled worker and record the per-suite counts.

### Verification order

1. Run permission tests with synthetic, uniquely labeled records and inspect model inputs, citations, exported files and persistent state. Include overlapping tags, mixed roles and revoked access.
2. Run transaction and concurrency checks on disposable PostgreSQL with pgVector. Coordinate competing writes at known boundaries. Repeat storage checks for local disk and an isolated S3 bucket.
3. Restore a backup produced during concurrent activity and reconcile every physical reference. Check archived data, report snapshots, model settings and the deletion queue before accepting retention changes.
4. Measure search, import, indexing and chat under representative data volumes. Record latency percentiles, heap, connection wait time, queued work and authorization correctness together.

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
