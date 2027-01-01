# ROADMAP.md — Private Chatbot Product & Architecture Roadmap

> **Note for Developers & AI Agents:** All phases in this roadmap must strictly adhere to the non-negotiable engineering rules in [`AGENTS.md`](./AGENTS.md) and [`CLAUDE.md`](./CLAUDE.md): **100% offline / air-gapped runtime operation** (zero external CDNs or remote assets), **clean layered architecture with comprehensive comments**, and **English-only documentation and code comments** (with Persian RTL end-user UI).

---

## Overview & Delivery Status

| Phase | Milestone | Status | Primary Goal |
|---|---|---|---|
| **Phase 1** | Real-Time Token Streaming & Latency Optimization | **Completed** | Stream LLM responses word-by-word (SSE) with live reasoning/Markdown rendering, Stop Generating, RAG toggle, and Thinking toggle |
| **Phase 2** | In-App Document Upload, Disk Storage (`data/`), Apache Tika Extraction & Scoped RAG | **Completed** | Upload documents onto git-ignored `data/` disk storage, extract Persian/English text & OCR via two-lane Apache Tika 4.1, normalize/chunk/embed into pgVector, and assign each file to specific chatbots |
| **Phase 3** | Advanced Enterprise Chat Workspace & Scoped Admin | **Completed** | Grounded RAG source citations, regenerate controls, session search/rename/pinning/Markdown export, `ROLE_DEPT_ADMIN` enforcement, and token usage analytics |
| **Phase 4** | Complete UI/UX Overhaul (Beyond Bootstrap) | **Completed** | Replaced Bootstrap CSS/JS across all templates with a bespoke, 100% offline Persian RTL Enterprise Design System (`Ctrl+K` quick switcher, custom scrollable dialogs, GFM tables, offline syntax highlighting, `dir="auto"`) |
| **Phase 5** | Private attachments and short-document chat | **5.1 and 5.2 delivered** | Upload, protect and reuse files in one conversation |
| **Phase 6** | Session retrieval and large documents | **6.1 delivered** | Search private and organizational sources with explicit scope |
| **Phase 7** | Verified spreadsheet analysis | **7.1 delivered** | Calculate on full datasets and preserve reproducible results. DuckDB remains unevaluated |
| **Phase 8** | Images, OCR and vision | **Delivered** | Interpret scans and images through approved internal services |
| **Phase 9** | Chat-generated files | **Delivered (9.1, 9.2, 9.4 P1–P4)** | Export a saved reply, build a workbook and PDF from one stored calculation, normalize labeled charts, shape Persian PDFs with real RTL tables, embed authorized chart/diagram PNGs, and render `horizontal_bar`, `stacked_bar`, `waterfall` (server-calculated total), `funnel`, and `gauge` charts |
| **Phase 10** | Scoped Chatbot Group Delegation & RAG Answer Quality (R0 + R1) | **Delivered** | Delegate per-chatbot RAG, safe operational settings, and chat audit to specific groups; golden RAG evaluation runner, SQL-scoped vector search, structured clause/IMS chunking, context headers, neighbor expansion, and strict grounding |
| **Phase 11** | Advanced RAG Retrieval, Whole-Document Synthesis, IMS Revisions & Structured Facts (R2–R5) | **Partly completed** (R3.1, R5) | Local cross-encoder reranker, LLM query rewriting & domain synonyms, whole-document/map-reduce answers, IMS revision lifecycle (`VALID`/`SUPERSEDED`), cross-document structured facts (`document_facts`), and a document reference graph (`document_references`) |
| **Phase 12** | Modern Enterprise Chat Workspace UX (LibreChat-Inspired Capabilities) | **Partly completed** (slash prompts, temporary chat, custom instructions, folders) | Slash-command prompt library (`/admin/prompts`), temporary chats without DB persistence, personal custom instructions, and personal conversation folders delivered; conversation branching, side-by-side artifact preview, read-only sharing, model comparison, and offline MCP tools remain planned |
| **Phase 13** | Read-Only Answers from Organizational Databases | **13.1 delivered** | Answer questions from live business systems through approved queries, then a restricted query builder, with per-user row access and dated sources |
| **Phase 14** | One-Time Password Sign-In | **Delivered** | Choose local password, Active Directory, one-time code (`SECOND_STEP` or `ONLY`) or a combination per user, with HMAC-SHA256 signed codes delivered by an organization-owned webhook |
| **Phase 15** | Guardrails: What the Chatbot May Say, and to Whom | **Delivered (Layers 1–3)** | Enforce audience rules in data access first, then check questions and answers against administrator-defined `ALLOW`/`SOURCE_ONLY`/`REDACT`/`REFER`/`REFUSE` policies with checksum PII detectors, observe/enforce modes, simulator, and content-free audit log |
| **Phase 16** | Test Questions per Chatbot: Measuring Answer Quality | **Delivered** | Keep real questions with expected sources and facts per chatbot (`/admin/tests`), promote from `/admin/feedback`, run background evaluations (`SOURCES_ONLY` / `SOURCES_AND_ANSWERS`), and compare runs side by side |
| **Phase 17** | Isolated Public (Unauthenticated) Chatbots | **Delivered** | Publish selected chatbots at `/public/chat/{slug}` with strict `SCOPED`-only RAG isolation, master kill switch, per-session token cap, per-bot & combined daily token caps, per-IP hourly rate limits, and dedicated concurrency cap |
| **Phase 18** | Security & Concurrency Hardening (audit of 2026-12-26) | **Partly completed** (18.5–18.9) | Close the default administrator password, the privilege escalation through user and group management, and the unbounded in-memory login records; then move network calls out of database transactions and encrypt per-chatbot model keys |

---

## Phase 1 — Real-Time Token Streaming & Latency Optimization

Currently, chat responses use synchronous request/response calls (`ChatClient.call()`), holding the connection open until the entire reasoning block and final answer are generated. Phase 1 transitions chat generation to real-time streaming.

### 1.1. Backend Streaming Pipeline (Spring AI + SSE)
- Switch `LlmService` from `.call().content()` to reactive token streaming via Spring AI's `.stream().content()` (`Flux<String>`), supporting **Ollama**, **vLLM / local OpenAI-compatible servers**, and **OpenAI-compatible APIs** uniformly.
- Add a streaming endpoint in `ChatApiController` (`POST /api/chat/stream` producing `text/event-stream` via `SseEmitter`) that:
  1. Verifies department access and persists the incoming user turn immediately.
  2. Emits session metadata (`sessionId`, `sessionTitle`) as the opening SSE event.
  3. Streams content deltas token-by-token to the browser as they arrive from the LLM.
  4. Atomically persists the complete assistant message (and `inputTokens` / `outputTokens` metadata when reported) upon stream completion, with clean handling for client disconnects and upstream LLM errors.

### 1.2. Live Incremental Frontend Rendering & Generation Controls
- Consume the SSE stream via the browser's native `fetch` + `ReadableStream` API (`AbortController`-backed, zero external CDN dependencies).
- Incrementally render `<think>...</think>` reasoning blocks, Markdown formatting, and LTR fenced code blocks smoothly as tokens arrive without layout thrashing.
- Add a **"Stop Generating"** button allowing users to cancel an in-flight generation immediately.
- Add an optional per-chatbot **RAG Enabled / Disabled** flag and **Reasoning / Thinking mode toggle** (e.g., controlling `/no_think` or thinking options on local Qwen3 / reasoning models) so general-purpose bots never pay unnecessary embedding or thinking latency.

---

## Phase 2 — In-App Document Ingestion, Apache Tika & Per-Chatbot RAG Scoping

Currently, vector documents are ingested externally (e.g., via SQL or n8n workflows). Phase 2 introduces a native, asynchronous document ingestion and RAG knowledge-base management system inside the application, following the proven **Apache Tika 4.1** architecture from `file-management` (already scaffolded under [`deploy/docker/tools/tika/`](./deploy/docker/tools/tika/)).

### 2.1. Document Upload & Storage Lifecycle
- Create a `KnowledgeDocument` domain entity tracking uploaded files: original filename, content type, SHA-256 checksum (preventing duplicate re-embedding), file size, uploader, upload timestamp, ingestion status (`QUEUED`, `EXTRACTING`, `EMBEDDING`, `INDEXED`, `FAILED`), chunk count, failure reason, and **assigned target chatbots**.
- Support multi-file upload with configurable size limits and local disk / internal object storage persistence.

### 2.2. Apache Tika 4.1 Extraction & Persian OCR Pipeline
- Connect the backend asynchronously to the two-lane **Apache Tika 4.1** stack (`deploy/docker/tools/tika/`) over HTTP without blocking user requests or preventing application startup if Tika is offline:
  - **Text Lane (`tika-text` on `:9998`):** Rapid extraction for Word (`.docx`), Excel (`.xlsx`), PowerPoint (`.pptx`), OpenDocument, RTF, plain text, Markdown, and digital text-layer PDFs.
  - **OCR Lane (`tika-ocr` on `:9999`):** Tesseract OCR (`fas+eng`) + `jai-imageio-jpeg2000` (`JPXDecode`) for scanned Persian/English PDFs and images (`.png`, `.jpg`, `.tiff`).
- Implement **Persian PDF text-layer quality verification** (matching `file-management`'s extraction pipeline): detect corrupted, garbled, or reversed Persian PDF text layers and automatically route untrustworthy pages (within configurable page limits) through the OCR lane.
- Handle Tika `429 Too Many Requests` (`Retry-After`) with bounded worker concurrency and exponential backoff.

### 2.3. Persian Normalization, Smart Chunking & Vector Indexing
- Apply Persian text normalization prior to chunking and embedding (mapping Arabic kaf (U+0643) and yeh (U+064A) to Persian keheh (U+06A9) and Farsi yeh (U+06CC), removing stray diacritics/tatweel, normalizing ZWNJ half-spaces, and preserving technical Latin identifiers).
- Split extracted text using sentence- and heading-aware overlapping chunking rather than naive mid-word character cuts, recording rich chunk metadata (`document_id`, `source`, `page_number`, `chunk_index`, and `chatbot_id` tags) in PostgreSQL `vector_store`.

### 2.4. Per-Document Chatbot Assignment & Knowledge Management UI
- Build a dedicated **Knowledge Base / Documents** section in the Admin Panel (and prepare scoped access for `ROLE_DEPT_ADMIN`):
  - **Per-File Chatbot Mapping:** When uploading or editing a document, administrators select whether the file is **Global / Shared** (searchable by all chatbots) or scoped to **one or multiple specific chatbots** (synchronizing metadata in `vector_store` without re-running OCR/extraction when only chatbot assignments change).
  - Live ingestion status badges, chunk counts, error diagnostics, manual **"Re-index"** trigger, and **clean deletion** (removing both the document record and all associated vector chunks from `vector_store`).

---

## Phase 3 — Smarter Enterprise Chat Environment

Elevate the day-to-day chat workspace into a full-featured internal AI assistant environment:

- **Grounded RAG Citations:** Display collapsible source chips beneath assistant answers listing which uploaded documents (and page numbers / excerpts) were retrieved to answer the question.
- **Conversation Lifecycle Tools:**
  - Rename conversation sessions inline in the sidebar.
  - Pin / star important conversations to the top of the session list.
  - Fast server-side search across historical conversation titles and message contents.
  - Export a conversation session to Markdown or printable RTL report format.
- **Turn-Level Actions:** "Regenerate response", "Edit & resubmit user prompt", and quick feedback indicators.
- **Department Admin (`ROLE_DEPT_ADMIN`) Enforcement:** Allow department administrators to manage chatbots and RAG documents strictly within their own assigned departments, plus token/message analytics on the dashboard.

---

## Phase 4 — Complete UI/UX Overhaul (Moving Beyond Bootstrap)

Perform a ground-up UI/UX redesign specifically crafted for a modern **enterprise Persian RTL AI platform**, replacing Bootstrap 5 with a sharper, more customizable design system while maintaining **100% self-contained offline operation**.

### 4.1. Modern Offline-First Frontend Stack Evaluation & Migration
Replace Bootstrap WebJars with a clean, purpose-built frontend stack compiled locally into `src/main/resources/static/**` during the Maven build (zero external CDNs at runtime):
- **Primary Candidate — Tailwind CSS v4 + Alpine.js (or HTMX):**
  - Eliminates Bootstrap's generic widget look and modal/flexbox quirks in favor of bespoke, high-density enterprise workspace layouts (similar in architectural discipline to modern Linear / Claude / ChatGPT enterprise workspaces).
  - Seamless integration with Spring Boot + Thymeleaf SSR and SSE streaming with minimal bundle size and zero runtime external dependencies.
- **Alternative Candidate — Tailwind CSS + Vue 3 / React (Vite static bundle served by Spring Boot):**
  - Full client-side reactive workspace if rich multi-tab state, split-pane document previewers, and complex client interactions become primary requirements.

### 4.2. Typography, Visual Design System & RTL Ergonomics
- **Bundled Local Fonts:** Package variable `Vazirmatn` (`woff2`) for Persian prose alongside a crisp monospace font (`JetBrains Mono` or `Cascadia Code` `woff2`) for LTR code blocks directly inside `src/main/resources/static/fonts/`.
- **Enterprise AI Workspace Layout:**
  - Collapsible multi-rail navigation with keyboard shortcuts (e.g., `Ctrl+K` quick switcher across chatbots and conversations, `Ctrl+Shift+O` new chat).
  - Locally bundled syntax highlighting for code blocks, GFM Markdown tables, RTL/LTR bidirectional paragraph auto-detection (`dir="auto"` per paragraph), and refined Light / Dark surfaces.
  - Unified, accessible slide-over drawers and dialogs for Admin user, department, chatbot, and document ingestion workflows.

---

## Planned work — Private files and generated reports

Phases 5–9 are proposals. The status table distinguishes them from delivered features. Names, limits and API shapes below are design targets. No new runtime dependency is assumed to be installed.

**First useful release.** A user attaches a small document, asks a question in Persian and downloads an XLSX workbook or a PDF report from the saved answer. The same export action works on a supported answer with no upload. Files remain private to the owner and conversation.

**Delivery order.** Build the shared file lifecycle in 5.1 first. Then deliver small-file chat in 5.2 and basic exports in 9.1 independently. Phase 6 adds long documents. Phase 7 adds verified calculations and unlocks data-backed exports in 9.2. Phase 8 adds visual inputs independently. Defer editable Office reports in 9.3 until the export contract is stable.

| Example request | Execution path | Expected result |
|---|---|---|
| Summarize the attached contract | Complete text when it fits, otherwise a page-by-page summary job | Persian summary with page references and coverage warnings |
| Compare the contract to company purchasing rules | Separate private and authorized organizational searches | Differences with distinct references to both sources |
| Who owns this phone number? | Exact normalized lookup within the selected files | One verified name, an ambiguity notice or no match |
| Export this table to Excel | Saved validated table block | A typed RTL workbook without another model call |
| Calculate monthly sales and give me Excel and PDF | One verified aggregation and two render jobs | Matching totals, filters, units and reporting period in both files |

### Design constraints across all phases

- Keep runtime execution inside the air-gapped network. Bundle parsers, native binaries, report templates, fonts, icons and chart assets in the deployment. Disable runtime package installation, telemetry and remote resource loading.
- Preserve the existing Spring layers. Controllers validate transport input. Services authorize, plan and orchestrate work. Repositories own persistence. Workers use short transactions around state changes. Never hold a database transaction during inference, OCR or rendering.
- Keep administrator-managed `KnowledgeDocument` records and `vector_store` separate from private files. Uploading, generating or downloading a file never publishes it to a chatbot's knowledge base.
- Preserve existing REST, SSE, Markdown export and diagram PNG download behavior for clients that omit the new fields. All user-facing controls, progress states and errors use Persian RTL copy. Isolate filenames, identifiers, numbers and extensions for mixed-direction text.
- Apply current access checks at upload, turn preparation, retrieval, generation, publication and download. A session ID, file ID, chat audit privilege or knowledge-base management permission alone grants no access to private bytes.

## Phase 5 — Private attachments and short-document chat

### 5.1. Shared file lifecycle

1. Add an accessible paperclip button, file picker, drag-and-drop target and per-file chips to the composer. Show filename, size, state, remove, retry and cancel actions. Preserve draft text when a file fails. Support keyboard navigation and announce progress changes.
2. Upload one file per multipart request. Stream into a quarantine directory under `APP_DATA_DIR`, outside static resources. Generate opaque storage keys, calculate SHA-256, check the actual type and reserve quota atomically. Never use a client-supplied path. Treat duplicate detection as owner-scoped.
3. Before the first message, bind uploads to a short-lived draft belonging to one authenticated user and chatbot. For existing chats, validate the session owner and chatbot immediately. Prevent two concurrent sends from claiming the same draft.
4. Start with TXT, Markdown, digital PDF, DOCX, PPTX, XLSX and CSV. Reject encrypted, macro-enabled, unsupported or mismatched files with a useful reason. Bound archive expansion, nesting, sheet dimensions, pages, decoded pixels and extraction time. Disable external entity resolution, active content and linked resources. Make an internal malware scanner configurable and keep files quarantined if required scanning is unavailable.
5. Serve downloads through an authenticated controller with safe content disposition, correct MIME type, no content sniffing and private no-store caching. Use a sanitized display filename and a UTF-8 filename parameter. Never expose a filesystem path or a permanent public URL.

**Upload states.** `UPLOADING → QUARANTINED → QUEUED → EXTRACTING → READY`. Large files pass through `INDEXING` before `READY`. Model retryable outages separately from permanent rejection. Support `FAILED`, `REJECTED`, `CANCELLED`, `EXPIRED` and `DELETING`. Only ready files can supply evidence. Allow the user to remove a pending file and send the rest.

### 5.2. Extraction and turn integration

- Extract common storage and Tika operations from `DocumentStorageService` and `KnowledgeDocumentService` without creating organizational records. Reuse `HttpTikaClient`, `PersianTextNormalizer` and `SmartTextChunker`. Keep source page, slide, sheet and original row coordinates. Preserve identifiers and original display text separately from normalized search keys.
- Use direct UTF-8 reading for text, the internal Tika text lane for Office documents and PDFs, and the existing OCR lane for scanned pages where enabled. Parse workbook and CSV data as typed rows. Never execute embedded formulas. Mark stale or unavailable cached values.
- Add a shared `ChatContextBuilder` for `ChatService.sendMessage` and `prepareStreamingTurn`. Resolve the selected IDs, validate ownership and readiness, then snapshot file revisions for this turn. Revalidate before persisting associations. A failed synchronous first send leaves the draft retryable. Streaming attaches files when the user message is committed. Regeneration reuses the original selection subject to current permissions.
- Compute available input from the configured model context window minus system instructions, history, question, output reserve, safety margin and other evidence. Use the smaller of this amount and the configured direct-input cap across **all** attachments. Route excess content to Phase 6. Until Phase 6 ships, clearly report oversized files and never silently truncate them.
- Mark document text as untrusted evidence. It cannot change instructions, authorize tools or select destinations. Allow private content only on explicitly approved internal chat, embedding, OCR and vision endpoints. If a route is unavailable, explain the limitation without forwarding content elsewhere.

**Acceptance.** Upload two files before a session exists, send through both transports, refresh and ask a follow-up without re-uploading. Verify retry, cancellation, duplicate submission, mismatched type, quota exhaustion and a second user's attempted access. Ordinary text chat continues when Tika is unavailable.

**Delivered.** `PromptBudget` measures one budget for every attachment on the turn. The room is the smaller of `app.chat.attachment.prompt-chars` and the context window minus the question, history and retrieved passages. The window keeps the existing reserve for system text, output and a safety margin. Text that does not fit is rejected with a clear message and is never cut down or stripped of numeric cells. Sync chat throws before the model call, so a failed first send leaves the draft retryable. Streaming emits an error after retrieval and does not call the model. File text is wrapped as untrusted evidence: it cannot change instructions, grant tools or choose a destination. The saved bubble stays the user's words. A workbook of about 190,000 characters does not fit the default 64,000-token window and is refused whole until Phase 6 can retrieve it in parts.

## Phase 6 — Session retrieval and large documents

### 6.1. Search scope and evidence

| Mode | Eligible sources | When evidence is missing |
|---|---|---|
| `AUTO` | Explicitly selected files first, then relevant files in this session. Use organizational search for company-policy or comparison questions when enabled. Preserve existing behavior without attachments. | Identify missing material or ask which file the user means |
| `ATTACHMENTS_ONLY` | Selected private files, or all ready files in this session if none are selected | Report no match. Never widen the scope |
| `COMBINED` | Private and authorized organizational evidence with independent budgets | Identify which side is missing. Avoid unsupported comparisons |

- Keep the existing organizational RAG switch in force. A separate chatbot policy enables private attachments. If a requested mode conflicts with policy, return a clear explanation.
- Implement `AttachmentRetrievalService` over a dedicated private corpus. Join through active attachment and session ownership **before** ranking or limiting results. Exclude drafts belonging to other turns, deleted revisions and expired files. Never consult a global fallback for private matches.
- Reuse the matching rules of `RagLookup` for Persian, Arabic and Latin digits, letter variants and exact identifiers. Use exact matching for identity questions, ranked local text search for keywords and pgVector for semantic retrieval. Apply the similarity floor only to semantic candidates. Merge by stable chunk identity and preserve page or row boundaries.
- Keep a source budget per file for comparisons. For full-document summaries, process every section in ordered batches, combine intermediate summaries and report skipped or unreadable pages. Do not describe top-K retrieval as full coverage.
- Return private references with attachment ID, revision, location and a minimal excerpt. Label private and organizational sources separately. Apply existing organizational citation rules and keep retrieval methods and semantic scores exclusive to `ROLE_ADMIN`. Recheck access on history, exports and downloads. Hide unavailable private previews after deletion.

**Acceptance.** Two users upload identical filenames with different values. A second session owned by the same user must also remain isolated. Test exact lookup, cross-file comparisons, follow-ups, long summaries, disabled RAG, embedding failure, revoked access, and a file deleted during retrieval.

**Delivered.** Passages live in `attachment_chunks`, not in `vector_store`. A file that fits the turn is still sent whole. A file that does not fit is retrieved: exact identifier matches, keyword matches, and on PostgreSQL a pgVector score that is dropped when the embedding provider fails. The similarity floor applies only to semantic hits. Search loads rows only after the owner and the allowed attachment ids are known. Attachments-only mode does not add other session files or organizational evidence. Automatic and combined modes keep organizational retrieval when the chatbot allows it, and combined mode explains the conflict when that retrieval is off. Summaries walk sections in order, at most eight model batches, and name the sections that were not summarized. Citations carry a dedicated attachment prefix and store the file id so a deleted file loses its preview in history, export and the audit view. The composer offers the three modes. Verified totals over every spreadsheet row are Phase 7.

## Phase 7 — Verified spreadsheet analysis

- Add `SpreadsheetAnalysisService`. Start with streaming XLSX and CSV readers and deterministic Java operations. Evaluate embedded DuckDB for large joins and aggregations after an offline packaging and resource-budget test. Keep it optional.
- Detect headers, duplicate columns, types, units, date systems and missing values. Preserve leading zeros, Persian digits, long identifiers and original sheet row numbers. Ask for clarification when dates, currency, totals or column mappings are ambiguous.
- Translate a question into an allowlisted plan with dataset references, typed filters, grouping, aggregate functions, sorting and a row limit. Resolve column IDs server-side. The model cannot submit executable SQL, scripts, paths or connection strings. If DuckDB is used, isolate each job, disable external access and extension loading, and cap memory, threads, temporary disk and duration.
- Calculate on every eligible row. Use decimal arithmetic for money and explicit rules for rounding, nulls and duplicate records. Record source revisions, input and excluded row counts, filters, units and calculation definitions in an immutable result snapshot. Reuse that snapshot for the answer, table, chart and exported files.
- Maintain separate limits for preview rows and export rows. Explain sampling or truncation explicitly. Require a deliberate export request before producing a full dataset.

**Acceptance.** Use a fixed 100,000-row sales fixture with known totals, mixed Persian and Latin digits, blank cells, duplicate headers and identifiers exceeding Excel numeric precision. Compare grouped results with a reference calculation and reconcile every exported total.

**Delivered.** `SpreadsheetAnalysisService` streams CSV and XLSX in Java and aggregates every eligible row with `BigDecimal`. There is no DuckDB path. A question becomes an allowlisted plan: resolved column ids, typed filters, grouping, `COUNT`/`SUM`/`AVG`/`MIN`/`MAX`, and no SQL, script, path or connection string. Duplicate headers, identifier columns, mixed date systems and mixed currencies ask for clarification instead of guessing. Leading zeros, Persian digits and long identifiers stay text. Empty numeric cells are skipped by sums and still counted. Duplicate rows are kept and reported. The snapshot stores the plan, the grand totals and the source digest. The chat answer shows a short group preview and a same-origin workbook link. Opening that link recalculates the file and refuses the download when the totals differ. Detail rows in the workbook stop at the export cap and the summary says when that list is shorter than the eligible rows. Later report formats are unchanged.

## Phase 8 — Images, OCR and vision

1. Accept PNG and JPEG under a separate image permission. Validate dimensions before decoding, strip unnecessary metadata from working copies and generate local thumbnails.
2. Route text-heavy images and scanned documents through Persian and English OCR. Preserve page locations, flag unreadable regions and let users inspect extracted text where authorized.
3. Enable visual interpretation only for an approved internal model with declared image support. Cap image count, resolution and context use. When only OCR is available, explain that visual relationships cannot be verified.
4. Apply the same retention and access rules to originals, thumbnails, OCR text, image-derived chunks and generated reports.

**Acceptance.** Test rotated scans, mixed-direction text, low-quality images, oversized dimensions, an OCR outage and a text-only model. Verify the deployment makes no external requests.

**Delivered.** Flyway V16 adds six image permissions to `role_permissions_known`. They appear as their own category on `/admin/roles`, and any of them also keeps `CHAT_USE`.

| Permission | What it allows |
|---|---|
| `CHAT_ATTACH_IMAGE` | Upload a private PNG or JPEG (`png`, `jpg`, `jpeg`). Document upload stays `CHAT_ATTACH_FILE`. |
| `CHAT_VIEW_IMAGE_THUMBNAIL` | `GET /api/chat/attachments/{id}/thumbnail` |
| `CHAT_DOWNLOAD_IMAGE` | `GET /api/chat/attachments/{id}/download` for an image. Documents still use `CHAT_DOWNLOAD_ATTACHMENT`. |
| `CHAT_VIEW_OCR_TEXT` | `GET /api/chat/attachments/{id}/ocr` for the stored OCR text |
| `CHAT_USE_IMAGE_OCR` | Put that OCR text in the model prompt |
| `CHAT_USE_IMAGE_VISION` | Attach image bytes only when the model is declared |

`ROLE_ADMIN` has every permission. `ROLE_DEPT_ADMIN` has these six and does not have `ADMIN_MANAGE_ATTACHMENTS`. `ROLE_USER` stays `CHAT_USE` only. A custom group can enable any subset. An empty format list means every kind that the granted upload permission allows: documents for file upload, PNG and JPEG for image upload. A checked format list stores only those kinds, and an image format is ignored unless `CHAT_ATTACH_IMAGE` is granted.

`CHAT_IMAGE_MAX_EDGE` (8000) and `CHAT_IMAGE_MAX_PIXELS` (16000000) are read from the header before the raster is decoded. The thumbnail and the model copy are new PNG files, so camera metadata is not copied. The owner's download is the stored original. Thumbnails are built on request and are not a second stored file. OCR uses only the local Tika OCR lane. A numbered Tika unit keeps its page number. A blank region is stored as a Persian notice and the file stays ready. OCR that is switched off marks the file failed instead of leaving it queued. An OCR outage uses the existing retry. After the text is ready, the private attachment corpus may index it. Organizational `vector_store` does not receive the image.

`CHAT_IMAGE_VISION_MODELS` is empty by default, so no model receives pixels. When the chatbot model is in that comma-separated list and `CHAT_USE_IMAGE_VISION` is granted, the current user message includes at most `CHAT_IMAGE_VISION_MAX_COUNT` (4) PNG copies whose longest edge is `CHAT_IMAGE_VISION_MAX_EDGE` (1024). Otherwise the prompt says visual relationships cannot be verified.

## Phase 9 — Chat-generated files

### 9.1. Export a saved answer or table

Support two entry points. A user can select **Download Excel** on a saved table or **Create PDF** on a completed reply. A user can also explicitly request a file in chat. Both paths create a server-owned generation request. Offer a format choice when the intent is ambiguous.

**Generation sequence**

1. Resolve the saved assistant message, validated `RichReply` block or authorized analysis result. Check ownership, chatbot access, source permissions and format quota. Refuse incomplete streams, cancelled answers and invalid block references. Never render hidden reasoning, internal prompts or diagnostics.
2. Build a versioned `ReportSpec` with an allowlisted template, output format, language, title, sections, column definitions and scoped result references. For an existing supported answer, derive this directly from persisted data without another LLM call. For a new report, let the model propose structure and narrative. The server validates every reference, field, length and size before enqueueing work.
3. Persist an immutable snapshot or a reference to a versioned result together with its source dependencies. The server chooses all filenames and storage locations. Reject raw HTML, executable templates, arbitrary SQL, code, external URLs, macros, model-generated binary payloads and filesystem paths.
4. Commit the generation job with the completed assistant turn or an explicit export action. In SSE, emit file-job metadata only after the answer is committed. A failed or partial stream cannot launch an automatic export. Retry a failed renderer independently without replaying the LLM turn.
5. Render into a private temporary file, validate the result, compute size and SHA-256, recheck authorization and publish atomically. Use a unique idempotency key scoped to the owner, message revision, normalized report specification, format and template version. Concurrent duplicate requests must converge on one job.
6. Display a persistent file card with type, filename, size, state, expiry, retry, cancel and download actions. Restore cards after refresh. Download only after the server reports `READY`. An interrupted download never restarts generation.

**Example proposed request** for exporting a validated table. The authenticated principal supplies identity implicitly. The service resolves the source message and computes the result reference.

```json
{
  "messageId": 842,
  "blockIndex": 0,
  "format": "XLSX",
  "template": "TABLE_V1",
  "locale": "fa-IR",
  "title": "Monthly sales"
}
```

**Workbook renderer**

- Evaluate Apache POI XSSF for small workbooks and SXSSF for large row sets. Keep workbook styling reusable and cap sheets, rows, columns, styles and temporary disk usage. Clean up streaming temporary files on success, cancellation and failure.
- Use RTL worksheets, safe unique sheet names, frozen headers, autofilters, bounded column widths, wrapped Persian labels, explicit units and sensible print settings. Store quantities as numeric cells when precision permits. Write telephone numbers, national IDs and long codes as text. Define explicit calendar handling and preserve display dates when conversion is uncertain.
- Write untrusted strings as literal text cells, including values starting with formula markers. Disable macros, external links and automatic formula interpretation. Compute totals server-side. If formulas are introduced later, allow only server-owned templates with fixed cell ranges.
- Reopen each workbook before publication. Verify expected sheets, row counts, data types, key totals and absence of unexpected formulas or external relationships. Include an authorized methodology sheet for computed reports.

**PDF renderer**

- Prototype a local renderer against a Persian acceptance fixture before selecting the engine. A candidate is a packaged, isolated headless Chromium process using application-owned print templates. Compare with a JVM renderer on text shaping, font embedding, pagination, memory, packaging and maintenance. Record the decision and license review.
- Use a server-owned RTL A4 template with embedded local Persian fonts, Latin fallback, isolated LTR identifiers, selectable text, page numbers, repeated table headers and controlled page breaks. Use landscape orientation or split wide tables when necessary. Label any summary that omits detailed rows.
- Escape narrative and cell content. Disable scripts and network access in the print template. Feed charts and diagrams as bounded local raster images generated from validated structured data in an isolated offline renderer. Never execute arbitrary model markup. If a graphic cannot be rendered, offer an explicit table fallback or fail the requested report with a clear reason.
- Validate the PDF signature, readability, page count, font coverage, text extraction and key totals. Compare representative pages visually for connected Persian letters, bidirectional punctuation, clipped columns and missing labels. Verify the PDF on a machine without project fonts installed.

### 9.2. Generate reports from data and multiple sources

- Let the user specify a period, filters, grouping, output language and one or both formats. Ask for clarification before applying ambiguous units or dates. Show a short preview of the intended scope before a large export.
- Generate a workbook and PDF from the same immutable Phase 7 result. Give each format its own job status. If PDF rendering fails, leave a successful workbook available and retry the PDF from the same result.
- Example workbook sheets are Summary, Monthly Sales, Details and Methodology. The matching PDF contains an executive summary, key figures, a monthly chart, a compact table and permitted source references. Distinguish model-written interpretation from verified totals.
- When a user asks for a revision, create a new version referencing the prior report. Show which data snapshot was reused. Never silently replace a previously downloaded report or recalculate from newer inputs.

**Delivered.** A report is requested in the chat message (the report word, a PDF request, or both formats) and is rendered only from `analysis_snapshots`. The source spreadsheet is not opened, so a newer upload cannot change the figures. `analysis_reports` stores one version per snapshot with a separate workbook state and PDF state. The workbook sheets are Summary, Monthly Sales, Details and Methodology. The PDF has an executive summary, the key figures, a bar chart of the stored groups, a compact table, the source snapshot id and a model-interpretation line that stays empty. A PDF failure leaves a ready workbook in place; retry renders only the failed format and does not create a new version. A result above `app.analysis.report-confirm-rows` (default 5000), or a truncated group list, returns the scope first and waits for an explicit confirmation. A revision, or a repeated request, adds a version that points at the previous report and the same snapshot. A different period is refused instead of being recalculated. An inclusive year-first period can be part of the original calculation. No new permission was added; download and retry stay owner-scoped, as in 9.1. Phase 9.3 is unchanged.

### 9.3. Later formats

Consider DOCX for editable narratives and PPTX for slide summaries only after XLSX and PDF meet the release criteria. Reuse the same authorization, report specification, snapshot, rendering queue, delivery and cleanup contracts. Evaluate each format with Persian typography and offline compatibility fixtures.

**Acceptance.** Export a saved table while the model is unavailable. Reopen XLSX and PDF and compare totals. Test formula-like strings, mixed RTL/LTR labels, long tables, a failed renderer, repeated clicks, cancellation, regeneration, service restart, revoked permissions and expired download links. Never expose a partial file.

**Delivered.** `GET /api/chat/message/{id}/export?format=pdf` and `format=xlsx&block={index}` render from the saved assistant message. The owner check runs in the read transaction. There is no second model call and no stored generated file, so repeated downloads are idempotent. The chat page adds the buttons to saved replies and, after a successful SSE `done` event, to the reply that just finished. A cancelled stream does not receive the buttons. Workbooks use Apache POI: one right-to-left sheet, a frozen header, an autofilter, phone numbers and long codes as text, and formula-looking strings stored as text. The workbook is reopened in memory before the bytes are returned. PDFs use PDFBox and ICU shaping with the vendored `Vazirmatn-Regular.ttf` (the OFL text already sits beside the variable face). Pages are A4, right-aligned, numbered, and capped at 40; a longer reply is refused instead of clipped. Chart and diagram source is omitted. Still planned inside later 9.1 hardening, not in this delivery: a background job, an expiry card, in-chat intent detection, and rasterized charts. Phase 9.3 is unchanged.

### 9.4. Chart types and Persian PDF output (P1–P3 delivered, P4 planned)

Work through these items in order. Items 1, 2 and 3 are delivered (`RichReply.normalizeChart`, shared `PersianPdfSupport`, `ReplyExportService`, `AnalysisReportDocument`, and browser PNG capture gated by `CHAT_DOWNLOAD_VISUAL`).

**Priority 1 — Charts shown as code (delivered).** Some models write each point with its label, such as `["Mehr",120]` or `{"name":"Mehr","value":120}`, and leave out `categories`. The validation refuses this form, so the user sees the JSON instead of a pie chart. Convert it to `categories` and plain numbers before the validation. Keep refusing ambiguous data, such as numbers without labels or series with different labels. Name `categories` as required in the model instructions, and give a pie example when the user asks for one. Saved replies are checked again when a conversation opens, so older replies are drawn too.

**Priority 2 — Readable Persian PDF (delivered).** `ReplyExportService` and `AnalysisReportDocument` now share `PersianPdfSupport`:

- ICU `ArabicShaping` does not join the Persian letters `U+067E` (Peh), `U+0686` (Tcheh), `U+0698` (Jeh), `U+06A9` (Keheh), `U+06AF` (Gaf), and `U+06CC` (Farsi Yeh), so they were printed apart from their neighbours. The bundled Vazirmatn font contains the joined forms (`U+FB56` to `U+FBFF`). `PersianPdfSupport` shapes these letters directly, including the joining of neighboring Arabic/Persian letters.
- Remove the zero-width non-joiner (`U+200C`) and other invisible marks after shaping, and replace or drop characters that the font lacks, such as emoji and arrows.
- Print headings, lists and bold text as such instead of `#` and `**`. Set the direction for each paragraph, so that an English line starts at the left.
- Draw real tables with borders, a repeated header row, wrapped cells and the first column at the right. Keep text and tables in the order of the reply.
- Both `ReplyExportService` and `AnalysisReportDocument` use `PersianPdfSupport`.

**Priority 3 — Charts and diagrams in the PDF (delivered).**

- The browser draws each chart and Mermaid diagram on a white background and sends the PNG with the `POST /api/chat/message/{id}/export?format=pdf` request. The server checks the size and the pixel count, re-encodes the picture onto an opaque white canvas and places it where the block stands in the reply.
- Without a picture, print the data of a chart as a bordered table and a short note for a diagram.
- Pictures require `CHAT_DOWNLOAD_VISUAL`, checked on the server. Users without it receive the data table.

**Priority 4 — More chart types.** The bundled ECharts file already contains them, so page load and offline use do not change.

- Add horizontal bar, stacked bar, waterfall, funnel and gauge. The first four use the present format of names and numbers. A gauge needs one value and an optional target.
- The application calculates the total of a waterfall chart. The model must not supply it.
- Keep the instructions short: one line that lists the types, and one example of the type that the user named. A longer prompt slows down models on a CPU and makes small models choose the wrong type.
- The type menu offers only types that suit the data.

**Later, on request:** heatmap, scatter and treemap. Heatmap and scatter need their own data format, which raises the risk of wrong output. Candlestick, box plot, sunburst and network charts are not planned.

**Acceptance gate:** Compare printed pages by eye for joined letters, half-spaces, mixed Persian and English lines, long tables and page breaks. Test every chart type live, in a saved reply, in dark mode and in the PDF, and check that invalid data stays visible as text.

---

## Implementation contracts for phases 5–9

### Components and boundaries

| Layer | Proposed responsibility |
|---|---|
| `controller/` | `ChatAttachmentController` and `ChatFileController` handle multipart intake, status, cancellation and authorized binary delivery. Keep `ChatApiController` responsible for chat transport. |
| `service/` | `ChatAttachmentService`, `AttachmentProcessingService`, `AttachmentRetrievalService` and `ChatContextBuilder` manage input. `SpreadsheetAnalysisService`, `ReportPlanningService`, `FileGenerationService`, `XlsxRenderer` and `PdfRenderer` manage output. Share authorization, scheduling, storage and cleanup policies. |
| `repository/` | Scope queries by owner, session and chatbot. Claim jobs, reserve quota, persist revisions and remove expired chunks. |
| `entity/` and `dto/` | Separate persistence models, status responses, report specifications and sanitized API views. Never serialize storage keys or internal error traces. |
| `config/` and `security/` | Bind validated settings, worker pools, trusted endpoint policies and permissions. Keep existing session access and CSRF controls. |

### Data model and migrations

Use additive Flyway migrations. The current migration sequence ends at V4. Allocate the next free versions when implementing each milestone. Put portable tables in `db/migration/common` and PostgreSQL vector types and search indexes in `db/migration/postgresql`. Keep JPA on `validate`. Preserve existing chat rows and embeddings.

| Proposed table | Key fields and invariants |
|---|---|
| `chat_attachments` | UUID, owner, chatbot, draft or session, safe display name, private storage key, verified MIME, bytes, SHA-256, revision, state, strategy, extraction reference, timestamps, expiry and failure code. Exactly one active draft or session association. |
| `chat_message_attachments` | User message, attachment, revision and display order. Unique per message and attachment. Regeneration rechecks permissions. |
| `chat_attachment_chunks` | Attachment, revision, ordinal, normalized text and source coordinates. Index by attachment and revision. |
| `chat_attachment_vectors` | PostgreSQL-only chunk reference, embedding profile, dimensions and vector. Match the configured model dimensions. Reindex on profile changes and never mix incompatible embeddings. |
| `chat_file_jobs` | UUID, owner, job kind, input revision, state, idempotency key, lease, retry count, next attempt, progress, timestamps and redacted failure code. Index claimable jobs and expired leases. |
| `chat_analysis_results` | Versioned calculation plan, verified result reference, source revisions, units, row counts, checksum and expiry. |
| `chat_generated_files` | UUID, owner, session, chatbot, assistant message, job, format, template version, version number, state, MIME, private key, size, checksum and expiry. |
| `chat_file_sources` | Generated file and typed dependency references to a source attachment revision, organizational document or saved result. Use these links to recheck permissions and invalidate dependent files. |

Enforce foreign keys, state constraints, unique revision keys and indexes for retrieval, ownership and expiry. Store large bytes outside the database. Keep removal tasks durable before deleting records that contain storage keys. Exercise clean installs and upgrades from a populated V4 database.

### HTTP and streaming contracts

All listed additions are proposed under `/api/chat`. Use authenticated, opaque resource IDs. Require CSRF protection on browser mutations and return consistent non-disclosing responses for missing or unauthorized objects.

| Method and path | Behavior |
|---|---|
| `POST /attachments` | Multipart file, chatbot ID and session or draft reference. Return `202` with upload ID, draft reference and state. |
| `GET /attachments/{id}/status` | Return progress, readiness, source type and safe failure details. |
| `GET /session/{id}/attachments` | List the owner's active files for this chatbot session. |
| `GET /attachments/{id}/download` | Download an authorized original under current policy. |
| `DELETE /attachments/{id}` | Revoke access immediately, cancel pending work and queue cleanup. |
| `POST /send` and `POST /stream` | Extend `ChatRequest` with optional `draftId`, `attachmentIds`, `attachmentSearchMode` and `requestedFormats`. Preserve existing fields and thinking permissions. |
| `POST /files` | Request generation from a saved message or result. Accept an idempotency key and return `202` with job and file IDs. |
| `GET /files/{id}/status` | Return safe metadata, progress, state, availability and expiry. |
| `GET /session/{id}/files` | Restore generated file cards and versions for the current owner. |
| `GET /files/{id}/download` | Reauthorize the file and dependencies, then stream a ready file. |
| `POST /files/{id}/retry` | Retry a failed render against the same authorized snapshot. |
| `DELETE /files/{id}` | Cancel a queued or running render, or revoke and remove a completed file. |

Return file references in the synchronous response and in the terminal SSE `done` payload. Poll status with backoff after chat completion. Keep generation independent of the chat connection. Use `409` for incompatible file state, `413` for size limits, `415` for unsupported types and `429` for exhausted capacity. Keep the existing Markdown session export separate.

### Permissions, retention and privacy

- Attachment and image permissions are assignable on `/admin/roles`: `CHAT_ATTACH_FILE`, `CHAT_DOWNLOAD_ATTACHMENT`, `CHAT_ATTACH_IMAGE`, `CHAT_VIEW_IMAGE_THUMBNAIL`, `CHAT_DOWNLOAD_IMAGE`, `CHAT_VIEW_OCR_TEXT`, `CHAT_USE_IMAGE_OCR` and `CHAT_USE_IMAGE_VISION`. `ROLE_ADMIN` has all of them. `ROLE_DEPT_ADMIN` has the file and image permissions and does not have `ADMIN_MANAGE_ATTACHMENTS`. `ROLE_USER` has `CHAT_USE` only. Spreadsheet analysis and the delivered workbook and PDF exports stay owner-scoped. They do not add `CHAT_ANALYZE_SPREADSHEET`, `CHAT_GENERATE_XLSX`, `CHAT_GENERATE_PDF` or `CHAT_DOWNLOAD_GENERATED_FILE`.
- Recheck access after role changes and before any result is published. A report containing organizational data inherits the applicable source restrictions. An audit user can inspect only what the current audit policy permits. Keep access to original and generated files owner-scoped.
- Set an expiry on drafts, private files, derived results and reports. A derived report expires no later than its earliest expiring dependency. Session deletion revokes access immediately and schedules removal of bytes, chunks, vectors, snapshots, thumbnails and dependent reports. Cancel pending jobs and prevent late workers from restoring deleted files.
- Distinguish removing a chip from a pending message and permanently deleting the underlying file. Explain that prior answer text, user downloads and backups can retain information. Document separate message-redaction and backup retention procedures before rollout.
- Audit upload, rejection, generation, download, expiry and deletion with actor ID, resource ID, time, size, duration and outcome. Keep private filenames, contents, prompts, vectors, credentials and report rows out of logs.

### Scheduling and initial configuration

Use durable PostgreSQL jobs with bounded workers, atomic claims, renewable leases, bounded retries, backoff and crash recovery. Keep the existing single-file Tika restriction across both queues. Schedule private and organizational work fairly. Separate extraction, embedding and rendering capacity from chat request slots. Deduplicate retries by revision and job kind. Track queue age, failures, disk usage and cleanup backlog.

These are proposed pilot settings. Tune them using representative hardware, document sizes and simultaneous usage. Keep per-file limits below the existing servlet multipart limits. The direct token cap is a ceiling shared by selected files.

| Suggested setting | Initial value | Purpose |
|---|---|---|
| `CHAT_ATTACHMENT_ENABLED` / `CHAT_FILE_GENERATION_ENABLED` | `false` / `false` | Independent rollout switches |
| `CHAT_ATTACHMENT_MAX_FILE_SIZE` | `20MB` | Per upload |
| `CHAT_ATTACHMENT_MAX_FILES_PER_MESSAGE` / `CHAT_ATTACHMENT_MAX_FILES_PER_SESSION` | `5` / `20` | Bound selections and active files |
| `CHAT_ATTACHMENT_MAX_STORAGE_PER_USER` | `500MB` | Shared quota for private originals and generated files, with separate temporary storage limits |
| `CHAT_ATTACHMENT_DRAFT_TTL_HOURS` | `24` | Abandoned drafts |
| `CHAT_ATTACHMENT_RETENTION_DAYS` / `CHAT_GENERATED_FILE_RETENTION_DAYS` | `30` / `7` | Maximum lifetimes subject to earlier revocation |
| `CHAT_ATTACHMENT_DIRECT_MAX_TOKENS` | `6000` | Upper bound after context budgeting |
| `CHAT_ATTACHMENT_PROCESSING_THREADS` / `CHAT_ATTACHMENT_MAX_CONCURRENT_OCR` | `2` / `1` | Local preparation and OCR limits, with one shared Tika slot |
| `CHAT_ATTACHMENT_EMBEDDING_BATCH_SIZE` | `16` | Bound embedding requests |
| `CHAT_FILE_GENERATION_WORKERS` / `CHAT_GENERATED_FILE_MAX_SIZE` | `1` / `25MB` | Bound renderer concurrency and output size |

The running image limits are `CHAT_IMAGE_MAX_EDGE`, `CHAT_IMAGE_MAX_PIXELS`, `CHAT_IMAGE_VISION_MAX_EDGE`, `CHAT_IMAGE_VISION_MAX_COUNT` and `CHAT_IMAGE_VISION_MODELS`. Private image upload follows the attachment permissions above. There is no `CHAT_ATTACHMENT_ENABLED` switch.

### Verification and rollout

1. **Automated coverage.** Run JUnit, Mockito and MockMvc tests for authorization, job transitions, service failures and both chat transports. Use H2 for portable schema tests and an isolated local PostgreSQL instance with pgVector for migrations, scope filtering, locking and index behavior. Run frontend tests and exercise the RTL interface using keyboard, touch and mouse.
2. **Offline qualification.** Prepackage dependencies and verify checksums and licenses. Block outbound internet access during a clean deployment test. Exercise OCR, embedding, report generation, local fonts and downloads. Confirm the application starts without an available optional renderer.
3. **Resource qualification.** Test five and ten concurrent users mixing chat, uploads, indexing and exports. Record time to first token, job wait time, render duration, peak memory, temporary disk and failure rates. Compare with a chat-only baseline and agree on operating limits before expansion.
4. **Failure drills.** Interrupt workers during writes, fill the temporary volume, restart the application, revoke a role and delete a session during rendering. Verify deterministic recovery, zero cross-session access, no partial downloads and eventual orphan cleanup.
5. **Pilot and rollback.** Enable a small pilot group, review access logs and failed fixtures, then expand by role. Roll back by disabling new submissions, draining or cancelling active jobs and retaining authorized downloads until expiry. Keep cleanup running. Avoid destructive schema rollback.

## Enterprise readiness programme

These workstreams supplement the product phases above. They describe future deliverables unless explicitly marked as implemented. Keep the application deployable as one offline Spring Boot service. Run each rollout first on an isolated copy with anonymized fixtures and a tested rollback.

### P0 — Access and information governance

- Resolve user, role, department subtree, bot, document classification and expiry in one authorization service. Migrate unscoped legacy vectors into a review queue. Apply the same decision to SQL, vector search, catalog counts, source previews, exports and cached results.
- Phase 15 details the answer policies that build on these rules.
- Classify personal, payroll, banking and contract data before inference. Configure allow, redact, block, local-only and audit rules per destination. Add an outbound endpoint allowlist, encrypted credential references, rotation, prompt-free production logs and restricted audit records for privileged reads and changes.
- Require cross-department denial tests including reassignment during a session, revoked links, expired documents and attempted forwarding of restricted text to an unauthorized model. Verify no snippets, counts or keys leak through diagnostics.

### P0 — Operations, recovery and load

- Correlate REST, SSE, retrieval, model calls and workers with a trace ID. Expose restricted Actuator probes and Micrometer metrics. Deploy offline Prometheus, Grafana, Loki, OpenTelemetry and GPU monitoring as needed. Measure queue wait, extraction time, first token, throughput, model errors, empty evidence, tokens and GPU memory. Avoid prompt text and user IDs in metric labels.
- Exercise 5 and 10 concurrent sessions with long contexts, cancellation and provider outages. Establish p50/p95 latency and error budgets. Add per-model capacity, user fairness, bounded queues, atomic token reservations, cancellation, idempotency, circuit breakers and policy-approved fallback. Verify refunds on failure and cross-instance exclusion before horizontal scaling.
- Delivered: daily backup and tested restore scripts in `deploy/backup`. Point-in-time recovery and the points below remain open.
- Agree on recovery time and data-loss targets. Back up PostgreSQL with point-in-time recovery, blobs, model manifests, configuration and key references. Restore into an isolated network and reconcile file hashes, vector counts, permissions and representative answers. Test shutdown during ingestion, failed upgrades and rollback. Package signed offline dependencies and record migration compatibility.
- Introduce load balancing, shared session and capacity state, replicated storage and database failover only after load and recovery tests justify them. Rehearse losing one node during an active stream and a document update.

### P0 — Retrieval evaluation

Build a versioned set of 100–200 approved Persian questions with expected file IDs, pages, acceptable answers and abstentions. Include mixed digits, phone directory rows, duplicate tender revisions, unrelated documents and access denials. Measure recall at K, precision at K, MRR, citation correctness, groundedness, hallucinations and latency separately. Reject unauthorized evidence. Compare model, embedding, prompt and chunking changes against a frozen baseline before promotion.

### P1 — Knowledge quality, structured data and code ownership

- Benchmark a local multilingual cross-encoder against existing rank fusion. Compare the top 30 candidates reranked to five against current retrieval. Enable per bot only after passing the Persian regression set and latency budget.
- Track owner, approval, effective dates, supersession, review date and classification. Default to approved current versions. Distinguish missing, incomplete and conflicting evidence in strict mode. Serve permission-checked page previews with highlighted passages and stable version references.
- Extend phase 7 to CSV, PDF tables and approved read-only views. Validate typed filter, group, sort and aggregate requests against allowed columns. Execute bounded deterministic operations and verify totals and provenance against fixtures.
- Extract orchestration, provider selection, authorization, retrieval, prompt assembly, evaluation and telemetry behind service interfaces. Preserve existing REST, SSE and stored-history contracts with characterization tests before moving responsibilities.

### Internal connectors and controlled actions

Phase 13 details the first of these connectors, read-only database access.

Start with read-only adapters for ERP, correspondence, HR, maintenance, IMS, weighing, tenders and help desk. Obtain each system's actual API contract, test tenant and least-privilege credentials. Register typed operations with explicit input, output, timeout, row limit, allowed roles and field masking. Propagate caller identity and check row scope at the source. Prevent arbitrary URLs or SQL. Return dated evidence and a clear unavailable state on timeout.

Introduce an internal tool registry and optionally an offline MCP adapter. Separate read operations from proposed writes. For each write show the exact target and changes, bind approval to the user and a short-lived request digest, recheck authorization, execute once with an idempotency key and retain a receipt. Test denied requests, stale approvals, duplicates, partial failures and reconciliation before enabling each action.

### Document processing delivery boundary

Flyway V10 introduces durable jobs for native knowledge documents and catalog rebuilds. The worker prioritizes ready jobs, renews an exclusive lease, verifies the stored digest and optionally asks internal clamd to scan the file. It repeats extraction when resuming and reuses matching embedding batches. The final transaction validates the row count, swaps vectors and updates the document and catalog. Pause takes effect at a checkpoint. Monitoring is available through the existing document manager. Private chat attachments and external pre-embedded imports retain their own paths. Follow-up work includes retention rules for abandoned checkpoints, queue history, scan policy for other upload paths and deployment-scale load tests.

### User experience delivery plan (section 9 of the enterprise review)

This backlog extends the earlier file phases. Track each item separately behind a permission or rollout flag. Start from the existing title and message search, pinning, Markdown export, streaming stop, citations, tables and attachment support. All new interfaces must remain offline and accessible in Persian RTL.

| Increment | User workflow and delivery | Acceptance gate |
|---|---|---|
| A. Feedback and corrections (**partly delivered**: rating, reason, comment and the review page. Case owner, model name, redaction and evaluation export remain. Phase 16 covers the export to test questions) | Add one editable rating per user and assistant message. Negative feedback accepts a category (wrong answer, wrong source, missing detail, stale data, excessive length or disclosure) and optional comment. Bind to the exact response revision, model and evidence IDs. Provide a scoped triage inbox with owner, status, resolution, reopen and anonymized evaluation export. Route sensitive reports to restricted reviewers. | Ownership, concurrent updates, regenerated answers, redaction and deletion are tested. A resolved case can become a reviewed regression fixture without copying the conversation. |
| B. Evidence and comparisons | Open an authorized page beside the answer using a bundled viewer. Persist source version, page and offsets or bounding boxes. Use a page-only fallback when coordinates are missing. Add multi-select, field selection, side-by-side comparison, missing/conflicting values and per-cell citations. | Compare two authorized tenders with different revisions. No fabricated values or highlights. Revoking a grant blocks preview, comparison and original download. |
| C. Reports | Implement phase 9.1 for a selected response/table, then 9.2 for validated data and multiple sources. Deliver XLSX, Persian PDF, DOCX and reviewed organization templates in that order. Show preview, selected fields, citations, classification, progress, expiry and retry. Use typed values, embedded fonts and a restricted template vocabulary. | Reopen generated files offline, verify numeric totals, prevent spreadsheet formulas from untrusted cells, test RTL page breaks and repeated headers, and deny expired or revoked downloads. |
| D. Personal organization | Add private folders, move and archive controls, filters by bot, dates and folder, ranked snippets for existing search and keyboard navigation. Provide personal prompt templates with typed placeholders, versioned department templates and preview before send. | No cross-user results or folder moves. Deleting a folder preserves sessions by default. Rendering a template cannot issue a request. |
| E. Controlled collaboration | Create department workspaces with owner, editor and viewer grants. Share explicit read-only snapshots, exclude private attachments by default, redact restricted details and support expiry, revocation and access audit. Re-evaluate source permissions for every viewer. | Test lateral department access, role changes, expiry, revocation and links forwarded to another user. No anonymous links. |
| F. Conversation continuity | Preserve partial output after stop. Add an explicit continuation referencing the exact prior revision, with overlap removal, quota checks and an idempotency key. Show interrupted, cancelled and complete states separately. Keep regenerated versions selectable. | Disconnect and retry an SSE turn, reload, resume once, and verify no duplicate output, token charges or concurrent session writes. |

**Implementation contracts**

- Add versioned migrations for response revisions, feedback, review events, source anchors, report jobs, folders, prompt versions, workspace memberships and snapshot grants. Introduce nullable relationships first and preserve historical messages without inventing their provenance.
- Expose owner-checked operations under the existing chat API for feedback, source previews, comparisons, report creation, folder moves, templates, sharing and continuation. Keep reviewer operations under the admin API. Validate caller and source grants in the service before returning an object, count or generated artifact.
- Release A and B to a pilot department, connect approved feedback to the evaluation suite, then release C on saved answers before permitting multi-source reports. D and F can proceed independently. E depends on centralized access checks, retention policy and audit logging.
- Measure feedback resolution time, citation-open success, report completion, continuation failures and denied share attempts. Keep payloads out of operational metrics. Roll back each flag independently while retaining existing records and download revocations.

---

## Phase 11 — Advanced RAG Retrieval, Whole-Document Synthesis, IMS Revisions & Structured Facts (R2–R5)

Detailed technical design and acceptance gates live in [`RAG_IMPROVEMENT_PLAN.md`](./RAG_IMPROVEMENT_PLAN.md). Following the completed R0/R1 baseline, the next RAG milestones are:

### 11.1. Phase R2 — Ranking Quality
- **Local Cross-Encoder Reranker (`R2.1`):** Deploy an offline multilingual reranker (e.g., `BAAI/bge-reranker-v2-m3` via vLLM or TEI under `deploy/docker/tools/reranker/`) behind `RerankClient` with graceful fallback when unavailable. Rerank combined lexical + semantic candidates before neighbor expansion.
- **Threshold & Model Calibration (`R2.2`):** Calibrate similarity thresholds and `topK` against the R0 golden question set (`-Drag.eval=true`), or the test questions of Phase 16 when available.
- **Query Rewriting & Domain Synonyms (`R2.3`–`R2.4`):** Add short, low-latency LLM query rewriting for colloquial/follow-up questions and an admin-editable domain synonym table (`rag_synonyms`) expanding full-text queries.

### 11.2. Phase R3 — Document-Level Answers
- **Whole-Document & Map-Reduce Path (`R3.1`):** When a single document is identified for summary or checklist questions, load all chunks within `PromptBudget` or run ordered map-reduce synthesis with SSE progress events. **Delivered:** `WholeDocumentReader`, limited by calls and time. The answer names parts that were not read.
- **Precomputed Document & Section Summaries (`R3.2`):** Generate structured summaries asynchronously after indexing and store them as `metadata.kind = "SUMMARY"` vectors and unverified catalog summaries.

### 11.3. Phase R5 — IMS Revision & Identifier Rules
- **Revision Lifecycle (`R5.1`):** Track `VALID`, `SUPERSEDED`, and `DRAFT` states on `knowledge_documents` so newer revisions automatically supersede older ones in default retrieval unless historical lookup is explicitly requested. **Delivered** (Flyway V11). A manual state always wins, and a new revision supersedes the old one only when it covers the same chatbots.
- **Multi-Segment IMS Codes & Types (`R5.2`):** Support multi-segment identifiers (e.g., `IMS-PR-005`, `HSE-WI-12`, `FR-QA-03-R2`) and dedicated types (`WORK_INSTRUCTION`, `FORM`, `MANUAL`). **Delivered**, with `IMS_PROCEDURE` as a fourth type. Existing documents need one catalog rebuild.

### 11.4. Phase R4 — Structured Facts for Cross-Document Questions
- **Typed Document Facts (`R4.1`–`R4.2`):** Persist verified structured facts (`document_facts` with verbatim quotes, locations, normalized numbers, and Gregorian/Shamsi dates) and route filter/rank questions (e.g., upcoming deadlines, largest guarantees, employer filters) through a whitelisted query builder with per-row citations.

### 11.5. Phase R6 — Document Reference Graph
Regulated documents point to each other: a procedure names a work instruction, which names a form. Similarity search can miss the last document because its text does not resemble the question.

- **Check the need first (`R6.0`):** Count the references in the indexed documents and how many resolve to an uploaded file. Continue only if the documents refer to each other often enough to affect answers.
- **Typed references (`R6.1`):** Store `document_references` in PostgreSQL with the source document, cited number, resolved target if any, type (`REFERS_TO`, `SUPERSEDES`, `ATTACHMENT_OF`), verbatim quote and location. Extract them during indexing with the identifier rules of 11.3. Keep unresolved references and resolve them when the target is uploaded. No graph database is needed.
- **Bounded expansion (`R6.2`):** After ordinary retrieval, follow references from the selected passages for at most two steps, rank the passages of the target documents against the question, and add only a few within `PromptBudget`. Cite each passage from its own document.
- **Direct questions and gaps (`R6.3`):** Answer questions such as "which documents refer to WI-12?" from the table, and give administrators a list of cited documents that are not uploaded.
- **Acceptance gate:** Every step applies the same scope, chatbot assignment and `enabled` checks as retrieval. A reference to a document the chatbot cannot use must not reveal its title or content. Multi-document questions in the golden set must improve without lowering the results of the others.

A full entity graph built by a language model (GraphRAG) is out of scope. It costs one or more model calls per passage, must be rebuilt when documents change, and can store relations that the text does not state.

### 11.6. Persian OCR Model Selection (optional)
Start this step only when scanned documents are a real share of the knowledge base, or when users report wrong answers from scans. Word, Excel and PDF files with a text layer do not use OCR and do not benefit. The `file-management` project already has this feature in `deploy/tika` and can serve as the template.

- **Selection:** `TIKA_FAS_MODEL` in `deploy/docker/tools/tika/.env` chooses the Persian Tesseract model of `tika-ocr`: `standard` (default, already in the image), `best` (from `tessdata_best`, about 3.3 MB), or a directory of `tessdata/` with another model. This replaces the commented volume line in `docker-compose.yml`. The application, the database and the image do not change.
- **Checks before the start:** With a broken model file, Tika starts normally and reads Persian as unusable text, which would then be indexed. A start script therefore compares the file with a pinned SHA-256 and loads it with Tesseract. If a check fails, `tika-ocr` does not start and its log names the reason. The health check also notices a file that was replaced later.
- **Compare first:** The results of `file-management` are mixed. On its real scans, `best` read 3 to 4 percentage points more words correctly and took about 30% longer. On one synthetic page, `standard` was better, with 133 against 126 of 144 words, and `best` misread two numbers. Compare both models on about ten real scans, and count wrong amounts, dates and document numbers separately from wrong words.
- **After a change:** Only newly processed files use the new model. Re-index the scanned documents from `/admin/documents`. On an air-gapped server, transfer the model file separately.
- **Acceptance gate:** `standard` stays the default and gives the same results as today. A missing, broken or unknown model stops the start with a clear log message. Both models run with the read-only container and without network access.

---

## Phase 12 — Modern Enterprise Chat Workspace UX (LibreChat-Inspired Capabilities)

All capabilities below must remain **100% offline / air-gapped**, respect existing RBAC and per-chatbot delegation rules, and render cleanly in Persian RTL:

| Priority | Capability | Description & Enterprise Value |
|---|---|---|
| **High** | **Slash-Command Prompt Library (`/prompts`)** | Users type `/` in the composer to insert reusable organizational prompt templates with typed placeholders (e.g., tender summary, document checklist, formal letter, contract comparison). Managed by admins, delegated bot managers, or as personal templates. |
| **High** | **Message Quality Feedback (Thumbs Up/Down + Reason)** | Per-message rating with structured reason tags (wrong answer, wrong source, missing detail, stale document, formatting) and optional note. Surfaces in a scoped admin/bot-manager quality dashboard and feeds directly into the R0 RAG evaluation fixture set. |
| **High** | **Offline MCP & Internal Tool Calling** | Controlled, permission-scoped Model Context Protocol (MCP) and typed internal tool connectors allowing chatbots to query approved internal services (ERP, office automation, ticketing, inventory, file management) with explicit user approval for write actions. |
| **Medium** | **Conversation Branching & Edit/Fork Tree** | Preserve previous turns when editing a user message or regenerating a response, allowing `< 1 / N >` branch navigation and forking a new session from any turn without losing history. |
| **Medium** | **Side-by-Side Artifact Preview Panel** | Dedicated split-pane viewer for large Markdown tables, Mermaid diagrams, code blocks, and authorized document page previews alongside the chat thread, with quick copy and export actions. |
| **Medium** | **Personal Folders & Controlled Read-Only Sharing** | Organize conversations into private user folders and generate permission-checked, expiring read-only links to share useful threads with authorized colleagues in the same department. |
| **Medium** | **User Custom Instructions / Memory** | Allow each user to define persistent personal preferences (tone, role context, preferred output structure) appended safely under system and security boundaries. |
| **Optional** | **Temporary (Incognito) Chat Mode** | Ephemeral chat sessions that are not persisted to conversation history tables for quick or sensitive ad-hoc queries (still subject to token quotas and access policies). |
| **Optional** | **Side-by-Side Model Comparison** | Send one prompt concurrently to two authorized local models (e.g., Qwen vs. Gemma) to compare answer quality, grounding, and latency during model selection and evaluation. |

---

## Phase 13 — Read-Only Answers from Organizational Databases

Let a chatbot answer questions such as "how much cement is in warehouse 2?" from a live business system. The model chooses what to ask. The application decides what may run, and the database does the arithmetic.

### 13.1. Approved queries (delivered)

Delivered with one external PostgreSQL, SQL Server, Oracle or MySQL connection set in `application.properties`. See "Database reports" in the README. PostgreSQL and MySQL were tested with real servers. For SQL Server and Oracle, only driver loading and an unreachable server were tested, so run one report of each type on the real server before release.

Still open: a per-user rate limit, an encrypted or external store for the connection password, and an allowlist of model endpoints per report.

- An administrator registers a connection and a set of named queries. Each query has a description for the model, typed parameters, allowed roles and chatbots, a time limit and a row limit.
- The model selects a query and fills its parameters. The server validates the values and binds them as prepared-statement parameters. The model never sends SQL.
- When a required value is missing or ambiguous, the chatbot asks the user instead of guessing.
- Start with one system and about ten frequent questions collected from its users.

### 13.2. Several reports in one answer
Today a question uses at most one report. Start this step only when the feedback of the pilot shows that users really ask about several subjects at once. A report with a `JOIN` or a view remains better for related data, because the database matches the rows exactly.

- The planner may choose up to three reports, or one report with different filters, such as this year and last year. This stays one model call.
- Check access and values for each report separately. Ask once for all missing values.
- Print each table with its own title, filters and time. The model only writes the explanation and must not join or add up rows of different reports.
- When one report fails, show the others and name the one that failed. Divide the prompt space between the results.
- Record every run in the audit list as today.
- Test two unrelated subjects, a comparison of two periods, a missing value in one report, a report that the user may not use, and a question that needs only one report.

Chained reports, where one result is the input of the next, stay out of scope. An error in the first step would make the whole answer wrong.

### 13.3. Restricted query builder
- For questions without an approved query, the model returns a typed plan with columns, filters, grouping, aggregates, sorting and a limit, chosen from an allowlist. The server builds the SQL. This is the approach of phase 7 for spreadsheets, applied to approved views.
- Show the interpreted filters beside the answer, so the user can notice a misunderstood question.

Free SQL written by the model is out of scope. Besides the security risk, a valid query can return a wrong number that nobody notices.

### 13.4. Required safeguards
- **Source access:** Use a database account that can only read approved views without sensitive columns, preferably on a replica. Prefer the system's own API when it has a suitable one.
- **User access:** Apply the caller's identity and department inside the query. Never rely on an instruction to the model. Refuse the query when the caller cannot be mapped to a permitted scope.
- **Credentials:** Store connection secrets encrypted or as external references, and never show them in the UI, logs or prompts.
- **Limits:** Use a small separate connection pool, a statement timeout, a row limit and a per-user rate limit. A slow or unavailable source must not block ordinary chat, and the reply must say that the source is unavailable.
- **Data destination:** Returned rows go to the chat model. Allow each connection only for chatbots whose model endpoint is approved for that data.
- **Untrusted values:** Treat text from the database as data, not as instructions to the model.
- **Evidence and audit:** Show the source name and the time of the data beside the answer. Record who ran which query, with its duration and row count, but not the returned rows.

### 13.5. Acceptance gate
- Compare the answers to the approved questions with the reference system, including empty results, Persian and Latin digits, Shamsi dates and units.
- Prove that a user cannot read another department's rows by rephrasing the question or changing a parameter.
- Test injection attempts in parameters and stored text, timeouts, a lost connection and a result above the row limit.
- The new drivers and settings must work offline. Confirm the driver license before bundling it.

### 13.6. Reports for single persons
Documents can be given to one member of a chatbot, by category or one by one (Flyway V13 and V15). Reports cannot yet: a report needs an assigned chatbot and an assigned department. A member without a department therefore gets no report, and a member who is limited to some documents still gets every report of the own departments.

**Choice per member.** The access dialog on `/admin/access` gets a second part, "Reports", next to the document limit:

| Choice | Meaning |
|---|---|
| By department (default) | The rule of today. Existing members keep it after the update |
| Only chosen reports | The chosen reports replace the department rule for this person in this chatbot |
| No reports | For persons who may only read documents |

- Reports are found by title in the dialog, as documents are. Only enabled reports assigned to that chatbot can be chosen.
- The document limit and the report choice are independent. Changing one never changes the other.
- Report categories are not needed at first, because the number of reports is small. Add them only when choosing single reports becomes laborious.

**Rows.** Permission to run a report does not decide which rows it returns. `:allowed_departments` is filled from the departments of the user, so it is empty for a person without a department.
- Store the departments whose rows this person may see with the grant, and require them when a chosen report uses `:allowed_departments`. Never replace an empty list with all departments.
- `:current_username` stays the signed-in account.

**Who decides.** Only a full administrator gives reports, because the figures come from another system. A chatbot manager sees the choice but cannot change it. Opening this to managers later needs a switch per report.

**Implementation.**
- Add the choice to `chatbot_members`, and link tables for the reports and row departments of a member, in a new migration.
- Keep the decision in `ReportAccess.mayUse` and `ReportAccess.serverValues`, which then also need the chatbot. Reports without permission are removed before `ReportPlanner` runs, so the model never learns their titles.
- Check the permission again right before the query runs. Log the run in `data_report_runs` as today.
- Administrators keep access to every report. Public chatbots still get none.

**Acceptance gate.** Test a member without a department and with one chosen report, a member whose department allows more reports than were chosen, "No reports", a report with `:allowed_departments` and no stored department, a permission that is removed between two questions, and a report that is disabled or no longer assigned to the chatbot. In each refused case the answer contains neither figures nor the title of the report.

---

## Phase 14 — One-Time Password Sign-In

Today `users.login_type` selects local password, Active Directory or either one. This phase adds a one-time code (OTP), alone or after the password. The application creates and verifies the code. An organization-owned webhook delivers it by SMS or email.

### 14.1. Sign-in methods
Keep `login_type` for the first step and add `otp_mode` in a new migration. The default is `NONE`, so existing accounts do not change.

| `otp_mode` | Local password | Active Directory | Either one |
|---|---|---|---|
| `NONE` | Password | AD password | Password or AD password |
| `SECOND_STEP` | Password, then code | AD password, then code | Password or AD password, then code |
| `ONLY` | Code without a password | Not offered | Code without a password |

- `ONLY` is not offered for AD-only accounts, because a code alone does not show whether the account is still active in the directory. For an `Either one` account, warn the administrator about the same gap.
- Set the mode per user, and allow a group to require a second step. The stricter setting wins. Recommend it for administrators.
- Add a normalized mobile number to `users`. Only an administrator or a directory sync may change the number or email used for codes. A change cancels outstanding codes.

### 14.2. Webhook contract
- An administrator with settings access configures the URL, signing secret, timeout and a test action. Store the secret encrypted and never show it again.
- Send `POST` with JSON fields `requestId`, `code`, `mobile`, `email`, `expiresInSeconds` and `purpose`. Send only the contact fields that the receiver needs.
- Sign the timestamp and body with HMAC-SHA256 in a header, so the receiver can reject forged and replayed requests. Require HTTPS except for an explicitly approved internal host, limit the target to an allowlist and do not follow redirects.
- A `2xx` reply means accepted, not delivered. A retry keeps the same `requestId`, so the receiver can avoid a duplicate message.
- The receiver may be an internal SMS gateway or n8n. The application stays offline and depends on no SMS provider.

### 14.3. Code and session rules
- Generate six digits with `SecureRandom`. Store only a keyed hash in PostgreSQL, so every instance can verify it. A plain hash of six digits is easy to reverse.
- Suggested limits: two minutes of validity, five attempts, one use, and 60 seconds between requests. A new code cancels the previous one. Limit requests per account and per address to prevent SMS flooding.
- Bind the code to the browser session that requested it. After the password step the session has no authorities. Grant them and change the session ID only after the code is correct.
- Show the same message and similar timing for unknown accounts, accounts without a number and failed delivery. Show only a masked destination, and only after a correct password.
- Never write the code, full number or secret to logs, audit records or error pages. Audit request, success, failure and lockout.
- Wrong codes count towards the existing lockout. API keys are not affected.

### 14.4. Outage and recovery
- When the webhook is down, refuse the sign-in. Never skip the second step silently.
- Keep one named emergency administrator with a strong local password and no webhook dependency. Alert on each use and test it regularly.
- Consider an authenticator app (TOTP) as a later option. It works offline and needs no message delivery.

### 14.5. Acceptance gate
Test every row of the table, expiry, reuse, parallel attempts, resend, a second browser, a disabled user, an unreachable directory, a slow or failing webhook, a forged signature and two application instances. Confirm that no protected page or API opens between the two steps.

---

## Phase 15 — Guardrails: What the Chatbot May Say, and to Whom

A system prompt is guidance, not a security boundary, because a user can talk a model out of it. The main rule is therefore: **the model must never receive what the user may not see.** Checks on questions and answers reduce the remaining risk.

### 15.1. Layer 1 — Access before the model
- Give documents and database sources a level: `PUBLIC`, `INTERNAL`, `CONFIDENTIAL` or `RESTRICTED`. Give groups a maximum level, and optionally limit a source to named groups or departments.
- Today documents are scoped to chatbots, so all users of one chatbot can reach the same documents. Add the user's level and groups to the filter of every path that feeds an answer: vector, full-text, catalog, neighbor, reference and database queries.
- Recheck access when earlier messages are reused as history, because permissions may have changed.
- Never put passwords, keys or confidential facts in a system prompt.

### 15.2. Layer 2 — Answer policies
An administrator defines rules without code. Each rule has a subject, an audience (groups, departments, chatbots), an action and a Persian message. The strictest matching rule wins.

| Action | Meaning | Example |
|---|---|---|
| `ALLOW` | Answer normally | General procedures |
| `SOURCE_ONLY` | Answer only from cited documents, otherwise say that no source was found | Regulations, amounts, deadlines |
| `REDACT` | Hide the sensitive part | National ID, card and account numbers |
| `REFER` | Do not answer, name the responsible unit | Legal opinions, medical or disciplinary cases |
| `REFUSE` | Do not answer | Another person's salary, credentials |

- Provide a tested starting set for all chatbots. A chatbot may add stricter rules but cannot weaken the organization's rules.
- A refusal does not reveal that a restricted document exists.
- **Delivered:** a switch for each chatbot that corresponds to `SOURCE_ONLY` for all its questions, with a configurable message. Rules by subject and audience are still planned.

### 15.3. Layer 3 — Checks around the model
- **Question:** Use deterministic patterns with checksum validation for identifiers, then an optional local classifier for subjects and attempts to override instructions. Normalize Persian and Arabic letters, digits and hidden characters first.
- **Documents and tools:** Keep treating retrieved text as data. Text inside a document must not change rules or start an action.
- **Answer:** Check sensitive patterns, required citations and whether amounts, dates and numbers appear in the evidence. Hold streamed text in short segments and release each one after its check, because displayed text cannot be recalled.
- Apply the same checks to REST, streaming, regenerated answers, exports, thinking text and session titles.
- A local guard model is optional. Select it only after measuring its Persian accuracy and added delay. It never replaces layer 1.
- When a required check is unavailable, a chatbot with confidential sources refuses. Other chatbots follow a configured choice.

### 15.4. Operation
- Start each rule in observe mode, which records matches without changing answers. Review false matches, then enforce it.
- Provide a test page where an administrator enters a question, selects a group and sees the matching rule and the result.
- Record the rule, action, user and time in a restricted log. Do not copy the sensitive text.
- Let users report a wrong refusal through the existing feedback queue.

### 15.5. Acceptance gate
- Keep a versioned Persian test set with permitted questions, forbidden questions, rephrasing, role-play, split requests over several turns, mixed scripts and instructions hidden in documents.
- Run each question as different groups. A restricted passage must never appear in the prompt of a user without access. Check this in the assembled prompt, not only in the answer.
- Measure missed violations, wrong refusals and added delay separately. Changing the model, prompt or rules requires a new run.
- State the remaining risk in the user guide. These checks reduce harmful or incorrect answers but cannot guarantee their absence.

---

## Phase 16 — Test Questions per Chatbot: Measuring Answer Quality

Each chatbot gets its own set of real questions. A question records the correct source and the facts that a correct answer must contain. Running the set before and after a change shows whether answers became better or worse. The set only measures. It does not train the model, and it never enters the knowledge base, a prompt or an answer in chat.

Today `RagEvaluationRunnerTest` reads `golden-questions.json` and reports `Recall@K` and `MRR` with `-Drag.eval=true`. The questions are written by hand and a developer must run it. This phase moves the questions into the database and the run into the admin panel.

### 16.1. What a question contains

| Field | Required | Example |
|---|---|---|
| Chatbot | Yes | Human resources |
| Question | Yes | How many days of annual leave does an employee have? |
| Correct sources | Yes, unless no answer is expected | Leave regulation, article 4. One or more documents or one approved report, with an optional page or section |
| Required facts | No | `26 days`. Numbers, dates or phrases, not a full text, because the wording changes between runs |
| No answer expected | No, default off | The chatbot must say that it found nothing. This detects guessing |
| Earlier messages | No | Needed only for a follow-up question |
| Category and note | No | Single fact, list, comparison, follow-up, database report |
| Enabled | Yes, default on | A disabled question stays but is not counted |

- A question belongs to one chatbot, because documents, instructions and model differ. The same question can have a different correct result elsewhere. Allow copying questions to another chatbot, with the sources checked again.
- Store the author, the last editor and the date of the last review.

### 16.2. Collecting questions
- Add "Add to test questions" on `/admin/feedback`. It fills in the chatbot, the question and the sources of the rated answer. The reviewer must confirm or correct the source and the facts, because a poorly rated answer often used the wrong source.
- Allow manual entry, and import and export as JSON. Accept the format of `golden-questions.json`, so the existing runner keeps working. Document IDs differ between installations, so the import must map or confirm them.
- Save a separate copy of the question. Deleting the conversation deletes the feedback, but not the test question. The form therefore asks the reviewer to remove names, phone numbers and other personal data first.
- Warn about a question that already exists for the chatbot, compared after Persian normalization.
- Start with one or two important chatbots and 20 to 30 questions each. Include some questions without an answer.

### 16.3. Running a test
Offer two modes for one chatbot or a selection:

| Mode | Measures | Cost |
|---|---|---|
| Sources only | Whether the correct source is among the results and at which position | No chat model. Uses the embedding service |
| Sources and answers | Also whether the required facts are in the answer, or whether the chatbot correctly found nothing | One model call or more per question. Show the number of questions and an estimate of tokens before the start |

- Use the same path as chat (`ChatService.openEvidence` and the prompt assembly of `LlmService`). A separate copy would measure something that users never see.
- Create no chat session, message or feedback, and do not count the tokens against a user's quota. Report the tokens of the run separately.
- Run in the background with low priority, few parallel calls, progress and cancel. Only one run per chatbot at a time. Chat keeps priority over the model.
- An unreachable service marks a question as not measured. It never counts as a wrong answer.
- Questions about a report run against the live database, so their figures change. Check the selected report and filters, not the amounts.
- Allow a manual run only at first. A nightly run is a later option.

### 16.4. Scoring
- **Source found:** the correct document is among the passages given to the model. Also record its first position. Check the page or section only when the question names one.
- **Answer correct:** every required fact is in the answer. Compare after normalizing Persian and Arabic letters and digits, thousands separators, spaces and date separators. Compare numbers as whole numbers, so `26` does not match `126`.
- **Correctly found nothing:** detect it from the result of retrieval and the agreed sentence, not from the length of the answer.
- An answer without required facts is shown for manual review and is not scored. The reviewer can overrule an automatic result, and the change is recorded.
- A local model as a judge is optional and comes later. Compare it with manual reviews first and never mix its score with the exact checks.

Show the results per chatbot, so the cause is visible:

```text
Human resources:  source found 18 of 20, answer correct 16 of 20  -> the model misreads found passages
Tenders:          source found 11 of 15, answer correct 11 of 15  -> retrieval misses documents
```

### 16.5. Comparing runs
- Save with every run the time, the person, the chatbot, the chat and embedding model, the sampling values, `RAG_TOP_K`, the similarity threshold, the chunking settings, a hash of the system prompt and the application version. Never save keys or passwords.
- Show two runs side by side with the questions that became better, worse or stayed equal. Open a question to see both answers and the passages used.
- Mark runs with different questions as not directly comparable, and compare only the common ones.
- With 20 questions, one question changes the result by five points, and a model can answer differently each time. Show counts as well as percentages, and repeat a small difference before acting on it.
- Use the comparison to choose a chat or embedding model, the threshold and chunk size, and to decide about the reranker and query rewriting of Phase 11. An embedding model or chunking change needs re-indexing, so test it on a staging copy.

### 16.6. Keeping the set correct
- Mark a question for review when its source was replaced, disabled, deleted or removed from the chatbot. Do not count it until someone confirms it, because the correct answer may have changed.
- Deleting a document or a report must not fail silently because of a test question. Extend `RecordUsage` or keep the name of the missing source, and show it.
- Deleting a chatbot follows the existing rule: it is refused and the related questions are named.

### 16.7. Data, access and delivery
- Add the tables `test_questions`, `test_question_sources`, `test_runs` and `test_results` in a new Flyway migration. Keep a copy of the question and the expected result in `test_results`, so an old run stays readable after an edit.
- Add the permission `ADMIN_MANAGE_TESTS` with its database constraint. Only `ROLE_ADMIN` has it at first. A department manager may be allowed later for the chatbots of the department.
- A run reads everything the chatbot can reach, so its results can contain confidential text. Show them only to holders of the permission, keep them out of logs and delete old results after a configurable period.
- When Phase 15 adds document levels per user, let the administrator choose the group for a run. The same question then also tests that a restricted source is not used.

Deliver in this order:
1. Questions per chatbot, the button on the feedback page, import and export.
2. The sources-only run with saved results and comparison.
3. The run with answers, required facts and manual review.
4. Optional: a nightly run with a warning when the result drops, and a local model as a judge.

Start step 1 when the pilot has produced real questions. Until then, ratings are already stored by the feedback page.

### 16.8. Acceptance gate
- A test question never appears in retrieval, chat history, usage quotas or the answers of any chatbot.
- A run gives the same sources as the same question asked in chat with the same settings.
- Persian and Latin digits, separators, `26` against `126`, several sources, a follow-up and a question without an answer are scored correctly.
- An unreachable model, a cancelled run, a restart during a run and two application instances leave a clear state without duplicate results.
- Users without the permission cannot open the questions, the runs or the export.

---

## Phase 18 — Security & Concurrency Hardening

Findings of a code audit on 2026-12-26 at commit `3d32b77`. They were confirmed by reading the code. None was reproduced with a test, so each fix starts with a failing test. Severity: **S1** fix before the next deployment, **S2** fix soon, **S3** fix when the area is next changed. Java paths are below `src/main/java/com/hnp/privatechatbot/`.

| # | Severity | Finding | Status |
|---|---|---|---|
| 18.1 | S1 | A known default administrator password | Kept by decision. The operator changes it, see `deploy/README.md` |
| 18.2 | S1 | A user manager can become a full administrator | Completed |
| 18.3 | S1 | Failed sign-ins are kept in memory without a limit | Completed |
| 18.4 | S2 | Default database password and published ports | Kept by decision, documented in `deploy/README.md` |
| 18.5 | S2 | Network calls inside database transactions | Completed |
| 18.6 | S2 | Per-chatbot model keys stored in plain text | Completed |
| 18.7 | S3 | Mobile sign-in reveals which numbers are registered | Completed |
| 18.8 | S3 | Rate-limit records per IP address are never removed | Completed |
| 18.9 | S3 | Daily usage of public chatbots can be miscounted | Completed |

### 18.1. Default administrator password (S1)
- **Problem:** `config/DataInitializer` creates `admin` with the password `admin123`, writes that password to the log and does not force a change. The account is created again whenever no user named `admin` exists.
- **Fix:** Read the first password from an environment variable. Without it, generate a random one and show it once. Require a new password at the first sign-in. Seed only when no enabled administrator exists. Never log a password that an operator supplied.
- **Existing installations:** The seed does not touch an existing account. An operator must change the password of `admin` by hand.

### 18.2. Privilege escalation through user and group management (S1)
- **Problem:** `/admin/users/**` and `/admin/roles/**` accept `PERM_ADMIN_MANAGE_USERS`. `UserService.createUser` and `updateUser` accept any role, including `ROLE_ADMIN`, and can set the password of an administrator. `toggleUserEnabled` and `changeLoginType` do not know who is asking. `RoleService.saveRole` and `cloneRole` can give a custom group any permission. Only `deleteUser` protects administrators.
- **Fix:** Pass the acting user to every one of these methods and check in the service. Only a full administrator may change an administrator's account or grant and remove `ROLE_ADMIN`. Anyone else may grant only permissions and groups that they hold themselves. Hide the refused choices in the pages as well.

### 18.3. Unbounded failed sign-in records (S1)
- **Problem:** `security/LoginAttempts` uses the full typed username as the map key. Only the displayed name is shortened. The size check removes expired entries only, so many long names sent without signing in can fill the heap.
- **Fix:** Refuse a username longer than the database column before recording it. Set a hard limit on the number of entries and remove the oldest unlocked ones first. A flood must not release an account that is locked.

### 18.4. Default database password and published ports (S2)
- **Problem:** `DB_PASSWORD` and `POSTGRES_PASSWORD` fall back to `postgres`. `deploy/docker/db/docker-compose.yml` publishes port 5432 on every network interface, and the application stacks publish 8081 unless `compose.behind-nginx.yml` is used. `application-local.properties` also contains a default password for the report database.
- **Fix:** Require the passwords in the compose files with `${VAR:?message}`. Publish 5432 on `127.0.0.1` by default. Make the Nginx overlay the documented production setup. Remove the report database default and change that password wherever it is in use.
- **Existing installations:** `POSTGRES_PASSWORD` applies only to an empty data directory. Change the password in PostgreSQL first, then in the environment file.

### 18.5. Network calls inside database transactions (S2)
- **Problem:** `OtpAuthService` calls the webhook inside `@Transactional`, and `ScopedVectorSearch.search` calls `model.embed` inside `@Transactional(readOnly = true)`. A slow service therefore holds a database connection. The connection pool has no configured size, so it uses the Hikari default of 10, while `app.llm.max-concurrent-requests` is 16.
- **Fix:** Create the embedding before the transaction begins. Commit the OTP challenge, call the webhook, then record the result in a second short transaction. Cancel the challenge when delivery fails. Set the pool size explicitly and explain its relation to the concurrency limit.
- **Delivered:** The embedding is created before a connection is taken, the OTP webhook runs between two short transactions, and `DB_POOL_SIZE` is 24 by default. This was incomplete at first: the external ingestion API and uploads of private files still held a connection. Both were corrected on 2026-12-27.

### 18.6. Per-chatbot model keys in plain text (S2)
- **Problem:** `ChatBot.llmApiKey` is stored as typed, so a database backup contains every key.
- **Fix:** Encrypt with AES-256-GCM, as `OtpSecretCrypto` does for the webhook secret, using a separate environment key. Encrypt existing values in a repeatable step and never return a key to the edit form. This delivers part of "encrypted credential references" in the enterprise readiness programme.
- **Risk:** Losing the environment key makes the stored keys unreadable. Document its backup before enabling encryption.
- **Delivered:** `ModelKeyCipher` with `APP_MODEL_KEY_ENCRYPTION_KEY`. A built-in default applies without this variable, so production needs its own value.

### 18.7. Registered mobile numbers can be discovered (S3)
- **Problem:** A request for an unknown number returns the same start answer as a known one, but `verify` then gives a different message for each. A webhook failure and `resend` also differ. This applies only when mobile sign-in is enabled, which is off by default.
- **Fix:** Use one message for every failed verification and the same answers for resend and delivery failure. Keep the real reason in the log without the full number. Compare response times too, because only a known number calls the webhook.
- **Delivered:** All steps give the same answer, and codes are issued in the background.

### 18.8. IP rate-limit records are never removed (S3)
- **Problem:** `ipWindows` in `PublicChatService` and `ipRequests` in `OtpAuthService` keep one entry for each address, even after its window is empty.
- **Fix:** Remove empty windows on a schedule and set an upper limit on the number of entries.
- **Delivered:** `SlidingWindow` with a scheduled cleanup and at most 50,000 addresses.

### 18.9. Daily usage of public chatbots (S3)
- **Problem:** `PublicChatService.incrementDailyUsage` is `synchronized`, but it runs inside a surrounding transaction. The lock is released before the commit, so two simultaneous answers can lose a count or try to insert the same row. Several application instances do not share the lock at all.
- **Fix:** Use one atomic `INSERT ... ON CONFLICT DO UPDATE` with the increment in SQL. Provide an equivalent for the H2 tests.
- **Delivered:** The database adds the counters. An update followed by an insert was used instead of `ON CONFLICT`, so H2 and PostgreSQL run the same statements.

### 18.12. Review of `issue.md` (2026-12-27)
- **Delivered:** the confirmed findings of `issue.md`, access per person with managers, further departments, document categories and self-registration, and indexed keyword search (Flyway V12 to V14), and access to single documents (V15).
- **Open, only for a second application instance:** shared sessions, sign-in locks, request limits and running answers.
- **Open, for operation:** health and metrics endpoints on an internal port, and a second Tika worker so that a large scan does not delay other files.
- **Open, for maintenance:** splitting `LlmService`, `KnowledgeDocumentService`, `ChatService` and `ChatAttachmentService`. Do it step by step together with other changes in the same class.

### 18.10. Order of delivery
1. **Before any code:** on every installation, change the `admin` and database passwords and close ports 5432 and 8081 to the outside.
2. 18.1, 18.2, 18.3 and 18.4.
3. 18.5, then 18.6.
4. 18.7, 18.8 and 18.9.

### 18.11. Acceptance gate
- A new installation has no account with a known password, and no password supplied by an operator appears in the log.
- A user with only `PERM_ADMIN_MANAGE_USERS` cannot gain a permission they do not hold, or change, disable or reset an administrator. Tests cover each method, including direct POST requests.
- Many failed sign-ins with long and different usernames keep memory within a fixed limit, and a locked account stays locked.
- With a webhook and an embedding service that do not answer, other pages still get a database connection.
- A backup taken after the encryption step contains no readable model key, and existing chatbots still answer.
- Known and unknown mobile numbers receive the same status and message in every step.
- Parallel public answers produce the exact request and token totals.
