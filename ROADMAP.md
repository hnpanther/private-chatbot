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

---

## Phase 1 — Real-Time Token Streaming & Latency Optimization

Currently, chat responses use synchronous request/response calls (`ChatClient.call()`), holding the connection open until the entire reasoning block and final answer are generated. Phase 1 transitions chat generation to real-time streaming.

### 1.1. Backend Streaming Pipeline (Spring AI + SSE)
- Switch `LlmService` from `.call().content()` to reactive token streaming via Spring AI's `.stream().content()` (`Flux<String>`), supporting **Ollama**, **vLLM / local OpenAI-compatible servers**, and **ArvanCloud / OpenAI-compatible APIs** uniformly.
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
- Apply Persian text normalization prior to chunking and embedding (unifying Arabic `ك`/`ي` variants to Persian `ک`/`ی`, removing stray diacritics/tatweel, normalizing ZWNJ half-spaces, and preserving technical Latin identifiers).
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
