# RAG_IMPROVEMENT_PLAN.md — Answer Quality for Tender and IMS Knowledge Bases

> **Note for Developers & AI Agents:** Every task below must follow [`CLAUDE.md`](./CLAUDE.md) and [`AGENTS.md`](./AGENTS.md):
> 100% offline runtime (every model and service runs inside the organization network), layered Spring Boot
> structure with full comments, and English-only documentation, comments and log messages.

## Goal

Users upload many tender packages (tender documents, evaluation criteria, contract drafts, bills of quantities)
and IMS documents (procedures, work instructions, forms, policies). They must get correct, cited answers from
the chatbot without reading the full documents. The following kinds of questions must work:

| Question type | Example | Current path |
|---|---|---|
| Single fact in one document | «مبلغ تضمین مناقصه ۱۲۳۴ چقدر است؟» | Catalog `DOCUMENT_QA` + passages |
| Requirement list spread over pages | «مدارک لازم برای ارزیابی کیفی مناقصه ۱۲۳۴ چیست؟» | Weak: 5 short passages |
| Whole-document summary | «خلاصهٔ مناقصه ۱۲۳۴ را بده» | Weak: no document-level path |
| Cross-document filter | «کدام مناقصه‌ها مهلتشان تا هفتهٔ بعد است؟» | Not supported |
| Comparison | «تفاوت شرایط پرداخت مناقصه ۱۲۳۴ و ۵۶۷۸» | Catalog `COMPARE`, budget split thin |
| Procedure lookup (IMS) | «طبق روش اجرایی کنترل مدارک، مسئول بازنگری کیست؟» | General retrieval, revision-agnostic |

## Current Pipeline (as reviewed)

1. `KnowledgeDocumentService` extracts text through Tika and splits it with `SmartTextChunker.chunkUnits`
   (`app.rag.chunk-size=700` **characters**, overlap 100). Chunk metadata: `document_id`, `source`,
   `chunk_index`, `page`, `unit_label`, scope keys.
2. `DocumentIndexService` embeds the chunks in batches of 32, stages them in `document_job_chunks`, then
   publishes them into `vector_store` atomically.
3. `DocumentCatalogService` / `CatalogExtractor` build catalog rows (type, number, subject, revision, a few
   regex fields) from cover chunks. `CatalogEnricher` can ask a loopback Ollama model for the subject only.
4. At question time `LlmService.retrieveRag` first tries `CatalogRetrieval.route` (rule-based
   `CatalogQuery` intents). Otherwise `retrieveRagResult` runs PostgreSQL full-text search
   (`RagTextRepository`, `'simple'` config) and pgVector similarity search, interleaves both lists in
   `mergePassages` and keeps `app.rag.top-k=5` passages.
5. `buildMessages` puts the chatbot system prompt, a short generic evidence instruction and the passages into
   one `SystemMessage`.

Net effect: the model sees at most about 5 × 700 = 3,500 characters (less than one page) of evidence per
question, cut at arbitrary points and without section context.

---

## Phase R0 — Measurement First

### R0.1 Golden question set and offline evaluation runner

**Why:** Every later task changes ranking. Without a fixed benchmark nobody can tell which change helped.

**Change:**
- Add `src/test/resources/rag-eval/` with a JSON set of 40–60 real questions (tender and IMS), each with the
  expected document ID(s), expected page(s) and a short reference answer. Real files stay out of git; the set
  references document IDs on a staging database.
- Add a test-scope runner (for example `RagEvaluationRunner`, disabled by default, enabled with
  `-Drag.eval=true`) that calls `LlmService.retrieveRag` for each question and records:
  - `recall@k`: the expected document/page appears in the returned citations;
  - `MRR`: rank of the first correct passage;
  - optionally the generated answer for manual review.
- Write the results as a CSV/Markdown report under `target/rag-eval/`.

**Acceptance:** a baseline report exists before any change in R1–R4, and each later task attaches a new report.

---

## Phase R1 — Fixes and Low-Cost, High-Impact Changes

### R1.1 Push chatbot scope into the vector query (correctness)

**Problem:** In `LlmService.retrieveRagResult`, `candidateK = ragTopK` (5) when `ragFilterKey` is blank.
`searchVectors` fetches the global top 5 from `vector_store`, and only then
`isDocumentVisibleToChatBot` removes `SCOPED` chunks assigned to other chatbots. If a "Tender" bot and an
"IMS" bot share the store, a tender question can lose most or all of its semantic hits to IMS chunks that
are closer in embedding space. No error is logged. (The full-text path is not affected: `RagTextRepository`
keeps reading rows until it has `limit` authorized passages.)

**Change:**
- Add a `ScopedVectorSearch` repository (JDBC, same style as `RagTextRepository`) that embeds the query once
  via `EmbeddingModel` and runs:
  ```sql
  SELECT id, content, metadata, 1 - (embedding <=> ?::vector) AS score
  FROM vector_store
  WHERE metadata->>'document_scope' = 'GLOBAL'
     OR (metadata->>'document_scope' = 'SCOPED'
         AND ? = ANY (string_to_array(metadata->>'assigned_chatbot_ids', ',')))
     OR metadata->>'document_scope' IS NULL          -- legacy/external rows, tag-checked in Java
  ORDER BY embedding <=> ?::vector
  LIMIT ?
  ```
- Keep `isDocumentVisibleToChatBot` as the final authorization check (defense in depth, required by the
  catalog boundary rule in `CLAUDE.md`).
- Interim fallback if the JDBC search is postponed: always over-fetch (`candidateK = ragTopK * 10`).

**Tests:** unit test in `LlmServiceTest` with two bots whose scoped chunks compete; the target bot must still
receive `topK` passages.

### R1.2 Structure-aware chunking with larger chunks

**Problem:** 700 characters is about 120 Persian words. Tender clauses and IMS procedure steps are routinely
longer, so an answer is split across chunks and only some of them are retrieved.

**Change in `service/tika/SmartTextChunker`:**
- Add a `StructureDetector` (same package) that recognizes boundaries, in priority order:
  - Persian/Latin clause numbering: `ماده ۵`, `بند ۳-۲-۱`, `3.2.1`, `۳-۲)`, `فصل`, `بخش`, `پیوست`;
  - IMS standard headings: `هدف`, `دامنه کاربرد`, `تعاریف`, `مسئولیت‌ها`, `شرح روش اجرایی`, `سوابق`,
    `مراجع`, `پیوست‌ها`;
  - short lines (< 80 chars) that are followed by a blank line and do not end in sentence punctuation.
- New method `chunkSections(List<SourceUnit>, int targetSize, int maxSize, int overlap)`:
  - group text into sections by those boundaries (sections may cross page boundaries; record
    `page_start` / `page_end`);
  - emit a section as one chunk when it is ≤ `maxSize`; split longer sections with the existing
    `splitSingleText`; merge very small adjacent sections up to `targetSize`.
- Record a `section_path` (for example `فصل ۳ › ماده ۵ › بند ۵-۲`) per chunk.
- New properties: `app.rag.chunk-size=1800`, `app.rag.chunk-max-size=2600`, `app.rag.chunk-overlap=200`,
  `app.rag.chunking=STRUCTURED|FIXED` (default `STRUCTURED`, `FIXED` keeps today's behavior).
- Keep `chunkSpreadsheetRows` and `TabularTable.knowledgeChunks` untouched.

**Migration of existing data:** changed chunk text changes fingerprints, so `DocumentIndexService.stage`
re-embeds automatically, but documents must be queued. Add an admin action "Re-index all" (low priority job,
reuse the V10 job queue) instead of a blocking migration.

**Tests:** `SmartTextChunkerTest` cases for Persian clause numbering, IMS headings, a section longer than
`maxSize`, and tiny sections that must be merged.

### R1.3 Contextual chunk header before embedding

**Problem:** a chunk such as «مبلغ ۵۰۰٬۰۰۰٬۰۰۰ ریال» carries no information about which tender or clause it
belongs to, so both the embedding and the LLM lose context.

**Change in `KnowledgeDocumentService` (chunk loop around `metadata.put(...)`):**
- Build a one-line header: `[<type label> <number> | <subject truncated to 80 chars> | <section_path>]`
  from the catalog row (when available) and the chunk's `section_path`.
- Embed and store `header + "\n" + chunkText` as the `vector_store.content`, and store the header separately
  as `metadata.context_header` so citation snippets can strip it.
- Because the catalog row is produced in `catalog.indexed(current, chunks)` after publication, move cover
  extraction (`CatalogExtractor.extract` on the first chunks) before chunk embedding, or compute the header
  from the filename + first-page extraction at chunk time.
- Keep the full-text GIN expression in V4 unchanged; the header text simply becomes searchable too.

### R1.4 Neighbor expansion (small-to-big)

**Problem:** even with better chunks, the matching chunk often starts mid-list.

**Change:**
- After merge and rerank, for each selected chunk load chunks `chunk_index - 1` and `chunk_index + 1` of the
  same `document_id` (V9 already indexes the document ID expression; add a composite expression index on
  `(metadata->>'document_id', (metadata->>'chunk_index')::int)` in **V17** if the plan shows a sequential
  scan).
- Only add a neighbor when it belongs to the same `section_path`, and stop when the evidence budget is spent.
- Budget evidence with the existing `PromptBudget.room(...)` against `app.chat.context-tokens` instead of a
  fixed passage count.
- New property: `app.rag.neighbor-window=1` (0 disables).

### R1.5 Stricter grounding instructions

**Change in `LlmService.buildMessages`:** extend the evidence instruction (English, as today):
- cite every factual statement as `[source | location]` using the passage headers;
- if the passages do not contain the answer, say so in one sentence and do not use general knowledge;
- never combine figures from different documents unless the user asked for a comparison; name the document
  for each figure;
- for requirements, required documents, steps or conditions, answer as a numbered checklist;
- quote amounts, dates and deadlines exactly as written in the passage.

Keep the instruction short; tune it against the R0 set.

---

## Phase R2 — Ranking Quality

### R2.1 Local cross-encoder reranker

**Problem:** `mergePassages` interleaves lexical and semantic lists by position only; neither list is ordered
by actual relevance to the question.

**Change:**
- Serve a multilingual reranker locally (for example `BAAI/bge-reranker-v2-m3`) via Hugging Face TEI or vLLM
  (`/rerank` endpoint). Add a Compose stack under `deploy/docker/tools/reranker/` with offline image and
  model volume, mirroring `deploy/docker/tools/vllm/`.
- Add `service/RerankClient` (interface) + `HttpRerankClient` (Java `HttpClient`, timeouts, no proxy) and a
  `NoopRerankClient` when `app.rag.rerank.enabled=false`.
- Retrieval flow: lexical (30) + semantic (30) → dedupe by chunk ID → rerank → keep candidates with
  `score >= app.rag.rerank.min-score` → top `app.rag.rerank.top-n` (default 8) → neighbor expansion.
- Use the same client inside `CatalogRetrieval.ranked` so document-specific questions benefit too.
- On reranker failure, log a warning and fall back to today's interleave (same degradation pattern as
  `searchVectors`).
- Store `RERANK` as an extra `RagCitationDto.Method` value with its score; visible to `ROLE_ADMIN` only,
  as the existing method metadata.

**Properties:** `RAG_RERANK_ENABLED`, `RAG_RERANK_URL`, `RAG_RERANK_MODEL`, `RAG_RERANK_TOP_N`,
`RAG_RERANK_CANDIDATES`, `RAG_RERANK_MIN_SCORE`.

### R2.2 Calibrate `topK`, similarity threshold and embedding model

- `RAG_SIMILARITY_THRESHOLD=0.60` is model-dependent. With the R0 runner, plot score distributions of correct
  vs. incorrect hits and pick the threshold per embedding model. With a reranker the vector threshold can be
  lowered (for example 0.35–0.45) because the reranker does the filtering.
- Benchmark Persian-capable embedding models that fit `PGVECTOR_DIMENSIONS=1024` (for example `bge-m3`,
  `multilingual-e5-large`) on the R0 set before changing models. Changing dimensions still requires
  recreating `vector_store`.

### R2.3 LLM query rewriting for follow-ups and colloquial questions

**Problem:** `buildRagQuery` and `CatalogQuery.resolveReference` rely on regexes (`FOLLOW_UP`,
`REFERENCE`). Colloquial or elliptical questions («شرایط پرداختش چطوره؟») are often missed.

**Change:**
- Add `service/QueryRewriter`: one short, non-streaming call to the chatbot's model (or a small local model,
  `app.rag.rewrite.model`) with the last 3 user turns, returning JSON `{ "query": "...", "keywords": [...] }`
  in formal Persian. Temperature 0, max ~150 tokens, 5–8 s timeout.
- Use the rewritten query for semantic search and `keywords` for full-text search; keep the original question
  for the final prompt.
- Run only when the regex detects a follow-up or the question is short (< 6 words) to limit latency.
- Fall back to the current regex behavior on timeout or invalid JSON.

### R2.4 Domain synonym list

- Add an admin-editable synonym table (**V17** or **V18**: `rag_synonyms(term, synonyms text[])`) seeded with
  tender/IMS terms, for example: تضمین ≈ ضمانت‌نامه ≈ سپرده؛ مهلت ≈ آخرین مهلت تحویل پاکات؛
  روش اجرایی ≈ رویه ≈ procedure؛ دستورالعمل کاری ≈ WI.
- Expand `RagLookup.words()` with synonyms (OR in `to_tsquery`) for the full-text path only.

---

## Phase R3 — Document-Level Answers

### R3.1 Whole-document context when a document is identified

**Problem:** for «خلاصه»، «چک‌لیست مدارک لازم»، «همه شرایط ...» about one identified tender, top-k passages are
never complete.

**Change:**
- In `CatalogRetrieval.route`, when intent is `DOCUMENT_QA` (or a new `SUMMARY` intent matched by
  «خلاصه|چک لیست|همه شرایط|کل») and exactly one document group is selected:
  - if the group's total chunk text fits `PromptBudget.room(...)`, load all chunks of the group in
    `chunk_index` order (deduplicating overlap) and send them as evidence;
  - otherwise run map-reduce: summarize/extract per section batch with the question, then answer from the
    partial results. Reuse the large-attachment approach in `AttachmentRetrievalService` rather than writing a
    second implementation (extract a shared `MapReduceAnswerer` if needed).
- Stream a short status SSE event (for example `meta` with `stage=reading`) so users know a longer answer is
  being prepared.

### R3.2 Precomputed document and section summaries

- After publication (low-priority job, same queue as catalog recovery), generate:
  - one document summary (~250–400 words) with a fixed outline per type (tender: subject, employer, scope,
    deadlines, guarantees, evaluation method, payment terms, duration; IMS: purpose, scope, owner, key steps,
    records);
  - optional per-section summaries for long sections.
- Store them as extra `vector_store` rows with `metadata.kind = "SUMMARY"` (same scope keys, same
  `document_id`) so they are retrieved, cited and deleted together with the document.
- Store the document summary also in the catalog row (`summary` already exists on `CatalogEntry`), marked
  unverified until an admin reviews it on `/admin/documents`.
- Never overwrite verified catalog edits (existing rule).

---

## Phase R4 — Structured Facts for Cross-Document Questions

### R4.1 Typed document facts table

**Problem:** questions that filter or sort across documents (deadlines, guarantee amounts, employers) cannot
be answered by passage retrieval at all.

**Change:**
- **V17/V18** `document_facts`:
  ```sql
  CREATE TABLE document_facts (
      id           BIGSERIAL PRIMARY KEY,
      document_id  BIGINT NOT NULL REFERENCES knowledge_documents(id) ON DELETE CASCADE,
      field        VARCHAR(64)  NOT NULL,   -- e.g. EMPLOYER, DEADLINE, GUARANTEE_AMOUNT
      value_text   TEXT,
      value_number NUMERIC(20,2),
      value_date   DATE,                    -- Gregorian; converted from Shamsi at extraction
      unit         VARCHAR(32),             -- e.g. RIAL
      location     VARCHAR(200),            -- page / section used as citation
      quote        TEXT NOT NULL,           -- exact source span
      confidence   SMALLINT NOT NULL,
      verified     BOOLEAN NOT NULL DEFAULT FALSE
  );
  CREATE INDEX idx_document_facts_field ON document_facts(field, value_date, value_number);
  ```
- Field schema per type (code constant, documented):
  - `TENDER`: `EMPLOYER`, `SUBJECT`, `DEADLINE`, `OPENING_DATE`, `GUARANTEE_AMOUNT`, `GUARANTEE_TYPE`,
    `ESTIMATED_COST`, `DURATION`, `LOCATION`, `QUALIFICATION_REQUIREMENTS`, `REQUIRED_DOCUMENTS`,
    `PAYMENT_TERMS`;
  - `PROCEDURE` / IMS: `DOCUMENT_CODE`, `REVISION`, `EFFECTIVE_DATE`, `OWNER_UNIT`, `APPROVER`,
    `RELATED_DOCUMENTS`, `RECORDS`.
- Extraction (`service/FactExtractor`): local LLM with JSON output over the cover and relevant sections, plus
  validation rules: the `quote` must occur verbatim in the chunk text (same rule as
  `CatalogEnricher.acceptQuote`); numbers and Shamsi dates are parsed in Java (reuse/extend
  `ShamsiDateUtil`), never trusted from the model. Extend `CatalogEnricher`'s loopback restriction to a
  configurable internal URL.
- Admin review UI on `/admin/documents/{id}`: list facts, edit, mark verified.

### R4.2 Fact-based question routing

- Add intents `FILTER` and `RANK` to `CatalogQuery` (for example «کدام ... مهلت ... تا»، «بیشترین تضمین»،
  «مناقصات کارفرمای X»).
- Prefer a constrained, whitelisted query builder (field + operator + value parsed in Java) over free
  text-to-SQL. Always join through the same authorization used by `DocumentCatalogRepository`
  (current global + explicit assignments on `INDEXED` files).
- Answer with a table plus citations (`location`, `quote`) per row; mark unverified facts in the answer.

---

## Phase R5 — IMS-Specific Rules

### R5.1 Revision and validity

- Add `status` (`VALID`, `SUPERSEDED`, `DRAFT`) and `superseded_by` to `knowledge_documents` (**V17+**).
  When a new revision with the same `DOCUMENT_CODE` is indexed, mark the older one `SUPERSEDED`
  (admin can override).
- Write `doc_status` into chunk metadata (update via `DocumentIndexService.changeScope`-style JSON patch,
  no re-embedding) and exclude `SUPERSEDED` rows from general retrieval and catalog answers unless the user
  asks for history («نسخه قبلی»، «بازنگری قبل»).

### R5.2 IMS identifiers and types

- `CatalogQuery.CODE` matches one letter group plus digits (`QP-05`). Extend to multi-segment codes such as
  `HSE-WI-12`, `IMS-PR-005`, `FR-QA-03-R2` and fold Persian/Arabic digits as today.
- Add catalog types `WORK_INSTRUCTION` (دستورالعمل کاری), `FORM` (فرم), `MANUAL` (نظامنامه/راهنما) to
  `CatalogExtractor.TYPES` and the `TYPE` pattern in `CatalogQuery`.

---

## Phase R6 — Extraction Quality (as needed)

- Tables in tender PDFs (bills of quantities, schedules) are flattened by Tika. For PDFs with detected tables,
  evaluate an offline layout parser (for example Docling running locally) as an optional third Tika-like lane
  that outputs Markdown tables; chunk tables as whole units.
- Track `TextQuality` per page and surface low-quality OCR pages on `/admin/documents` so admins can replace
  bad scans.

---

## Suggested Order and Effort

| Order | Task | Effort | Expected impact | Status |
|---|---|---|---|---|
| 1 | R0.1 Golden set + runner | S | Enables everything else | **Delivered** (`golden-questions.json` + `RagEvaluationRunnerTest`) |
| 2 | R1.1 Scoped vector query | S | Fixes silent recall loss with several bots | **Delivered** (`ScopedVectorSearch`) |
| 3 | R1.2 Structured chunking | M | High | **Delivered** (`StructureDetector`, `chunkSections`, `POST /admin/documents/reindex-all`) |
| 4 | R1.3 Contextual header | S | High | **Delivered** (`context_header` + snippet stripping) |
| 5 | R1.4 Neighbor expansion | S | Medium-High | **Delivered** (Flyway `V18` index + `PromptBudget`-bounded same-section expansion) |
| 6 | R1.5 Grounding instructions | S | Medium | **Delivered** (`LlmService` checklist, verbatim quote, and inline citation rules) |
| 7 | R2.1 Reranker | M | High | Planned |
| 8 | R2.2 Calibration | S | Medium | Planned |
| 9 | R3.1 Whole-document answers | M | High for summary/checklist questions | Planned |
| 10 | R5.1-R5.2 IMS revision + codes | M | High for IMS | Planned |
| 11 | R2.3 Query rewriting, R2.4 synonyms | M | Medium | Planned |
| 12 | R3.2 Precomputed summaries | M | Medium-High | Planned |
| 13 | R4.1-R4.2 Structured facts | L | Enables cross-document questions | Planned |
| 14 | R6 Extraction quality | L | Depends on source files | Planned |

S = up to 2 days, M = 3–7 days, L = more than a week (single developer estimate).

## Documentation to Update When Implemented

- `CLAUDE.md`: RAG sections, environment variable table (new `RAG_*` properties), file map.
- `ROADMAP.md`: add this work as a phase and track delivery status.
- `deploy/docker/tools/`: reranker Compose stack and `.env.example`.
