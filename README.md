# Private Chatbot

A private, multi-department chatbot web application built with Spring Boot 4.2.0 and Spring AI 2.1.0.
Access is role- and department-based: users can only interact with chatbots assigned to their department.
Admins manage users, departments, and chatbots through a dedicated panel.

## Features

- **Real-time SSE token streaming** — word-by-word live response generation (`POST /api/chat/stream`) with live `<think>` reasoning accordion, incremental Markdown/code rendering, **"Stop Generating"** abort control, and per-chatbot / per-turn **Thinking** and **RAG** toggles
- **In-app RAG Knowledge Base & Sequential Apache Tika 4.1 Queue** — multi-file drag-and-drop upload stored on local disk (`./data`, git-ignored), processed strictly **one file at a time in FIFO order** via two-lane Apache Tika 4.1 (`tika-text:9998` + `tika-ocr:9999` Persian/English OCR with reversed/corrupted PDF repair); if Tika is temporarily offline, documents stay `QUEUED` and automatically index as soon as Tika comes back online
- **Grounded RAG source citations** — assistant replies display interactive source pills (`filename • page/chunk`) with expandable chunk snippet previews
- **Enterprise authentication (Local + Active Directory / LDAPS)** — supports multi-controller AD failover, custom PKCS12 truststore pinning, per-user login restrictions (`Any` / `Local-only` / `AD-only`), brute-force account lockout, and department-scoped `ROLE_DEPT_ADMIN` management
- **Hierarchical department-scoped access** — departments support multi-level parent/child hierarchies (e.g., `IT › Helpdesk`); members and department admins of a parent unit automatically inherit access to chatbots of all its child sub-departments
- **Multiple LLM backends** — global OpenAI-compatible endpoint, per-chatbot overrides (vLLM, OpenAI, ArvanCloud `apikey <key>`), or local Ollama
- **Bespoke 100% Offline Persian/RTL Enterprise Workspace** — custom high-density RTL design system (no Bootstrap CSS/JS template dependency) with Light/Dark themes, `Ctrl+K` global quick switcher, GFM tables, offline code syntax highlighting, session pinning, inline rename, full-text conversation search, regenerate, and Markdown export
- **100% Offline-ready** — all UI assets, styles, scripts, and icons are bundled locally via WebJars and static resources; zero CDN or internet access required
- **Daily log rotation** — Logback writes to `ProdLogs/app.log`, archives to `ProdLogs/ArchiveLog/`

## AI-Assisted Development (Vibe Coding)

If you are developing or extending this project using an AI coding agent (Claude Code, Cursor, Antigravity, Copilot, Codex, Windsurf, etc.), **instruct the agent to read [`AGENTS.md`](./AGENTS.md) and [`CLAUDE.md`](./CLAUDE.md) first**.

Those files define the architectural context and the mandatory project rules:
1. **Strict Offline Capability:** Every UI asset and runtime dependency must remain self-contained (zero external CDNs, remote fonts, or internet calls).
2. **Clean, Commented, Standard Code:** Maintain standard layered Spring Boot structure with clean, transparent code and comprehensive comments across all layers.
3. **English-Only Documentation & Comments:** All `.md` documentation files, Javadocs, inline comments, and logs must be written strictly in English.

## Prerequisites

- Java 25+
- Maven (or use the included `mvnw`)
- Docker (for PostgreSQL + pgVector)
- An OpenAI-compatible LLM API endpoint or a local Ollama instance

## Quick Start

### 1. Start the database (PostgreSQL 18.7 + pgVector)

Run directly from the **project root** (no `cd` required):

```bash
cp deploy/docker/db/.env.example deploy/docker/db/.env
docker compose -f deploy/docker/db/docker-compose.yml --env-file deploy/docker/db/.env up -d
```

*(Alternatively, run a standalone container directly:)*

```bash
docker run -d \
  --name private-chatbot-db \
  -e POSTGRES_DB=chatbot_db \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD=postgres \
  -p 5432:5432 \
  pgvector/pgvector:0.8.7-pg18-trixie
```

### 2. Configure environment variables

```bash
# Required — LLM chat endpoint
export AI_BASE_URL=https://your-llm-endpoint/v1       # must end with /v1
export AI_API_KEY=your-api-key                         # or: apikey your-key (ArvanCloud)
export AI_CHAT_MODEL=your-model-name

# Required — embedding endpoint (for RAG)
export AI_EMBEDDING_BASE_URL=https://your-embed-endpoint/v1   # must end with /v1
export AI_EMBEDDING_API_KEY=apikey your-embedding-key         # or Bearer key
export AI_EMBEDDING_MODEL=text-embedding-3-small
```

### 3. Run the application

```bash
./mvnw spring-boot:run
```

Or on Windows:

```cmd
mvnw.cmd spring-boot:run
```

### 4. Log in

Open `http://localhost:8081/login`

Default credentials (change immediately in production):
- **Username:** `admin`
- **Password:** `admin123`

## Environment Variables

| Variable                | Default                                          | Description |
|-------------------------|--------------------------------------------------|-------------|
| `DB_URL`                | `jdbc:postgresql://localhost:5432/chatbot_db`    | PostgreSQL JDBC URL |
| `DB_USERNAME`           | `postgres`                                       | Database username |
| `DB_PASSWORD`           | `postgres`                                       | Database password |
| `AI_BASE_URL`           | `http://localhost:8001`                          | **Global chat API base URL. Must end with `/v1`.** The SDK appends `/chat/completions` automatically. Example: `https://api.arvancloud.ir/ai/v1` |
| `AI_API_KEY`            | `changeme`                                       | Global chat API key. For ArvanCloud, prefix with `apikey `: `apikey 283de96a-...`. For standard OpenAI-compatible APIs use the bare key or `Bearer <key>`. |
| `AI_CHAT_MODEL`         | `DeepSeek-R1-qwen-7b-awq`                       | Chat model name as returned by the provider |
| `AI_MAX_TOKENS`         | `3000`                                           | Maximum tokens the model can generate per response |
| `AI_TEMPERATURE`        | `0.7`                                            | Sampling temperature (0 = deterministic, 1 = more creative) |
| `AI_EMBEDDING_PROVIDER` | `OPENAI_COMPATIBLE`                              | Embedding backend: `OPENAI_COMPATIBLE` or `OLLAMA` |
| `AI_EMBEDDING_BASE_URL` | *(falls back to `AI_BASE_URL` or `OLLAMA_BASE_URL`)* | Embedding API base URL. For OpenAI-compatible **must end with `/v1`**. For Ollama falls back to `OLLAMA_BASE_URL`. |
| `AI_EMBEDDING_API_KEY`  | *(falls back to `AI_API_KEY`)*                   | Embedding API key (OpenAI-compatible only). Same `apikey`/`Bearer` prefix rules. |
| `AI_EMBEDDING_MODEL`    | `text-embedding-ada-002`                         | Embedding model name. For Ollama use e.g. `nomic-embed-text`. |
| `PGVECTOR_DIMENSIONS`   | `1024`                                           | **Must match the output dimension of your embedding model.** Common values: 1024, 1536, 3072. Changing this requires recreating the `vector_store` table. |
| `OLLAMA_BASE_URL`       | `http://localhost:11434`                         | Base URL for the global Ollama instance (used when chatbot provider is OLLAMA and no per-bot URL is set) |
| `OLLAMA_MODEL`          | `llama3`                                         | Default Ollama model name |
| `CHAT_HISTORY_LIMIT`    | `20`                                             | Maximum number of prior messages included in each LLM request |
| `RAG_TOP_K`             | `5`                                              | Maximum number of documents retrieved from pgVector per query |
| `RAG_CHUNK_SIZE`        | `700`                                            | Target maximum characters per extracted RAG text chunk |
| `RAG_CHUNK_OVERLAP`     | `100`                                            | Character overlap carried between consecutive chunks |
| `APP_DATA_DIR`          | `./data`                                         | Local git-ignored disk directory storing uploaded RAG documents |
| `UPLOAD_MAX_FILE_SIZE`  | `50MB`                                           | Maximum size per uploaded document |
| `TIKA_ENABLED`          | `true`                                           | Enable Apache Tika 4.1 extraction for PDFs, Office documents, and images |
| `TIKA_TEXT_URL`         | `http://127.0.0.1:9998`                          | Fast non-OCR Tika container URL (`tika-text`) |
| `TIKA_OCR_URL`          | `http://127.0.0.1:9999`                          | Persian/English Tesseract OCR Tika container URL (`tika-ocr`) |
| `TIKA_OCR_ENABLED`      | `true`                                           | Enable OCR lane for images and scanned/corrupted-encoding PDFs |
| `TIKA_RETRY_DELAY_SECONDS` | `15`                                         | Automatic retry interval (seconds) while queued files wait for Tika to come online |
| `LOG_PATH`              | `ProdLogs`                                       | Directory for the active log file and daily archives |
| `SERVER_PORT`           | `8081`                                           | HTTP server port |
| `AUTH_MAX_FAILED_ATTEMPTS` | `5`                                           | Consecutive failed password attempts before locking a username |
| `AUTH_LOCK_MINUTES`     | `15`                                             | Minutes a locked username remains blocked |
| `AD_ENABLED`            | `false`                                          | Enable Active Directory authentication (`app.auth.ldap.activedirectory.enabled`) |
| `AD_DOMAIN`             | *(empty)*                                        | Active Directory UPN domain (e.g. `corp.example.com`) |
| `AD_URL`                | *(empty)*                                        | Space- or comma-separated Domain Controller URLs (e.g. `ldaps://dc01.corp.example.com:636 ldaps://dc02.corp.example.com:636`) |
| `AD_CONNECT_TIMEOUT_MS` | `5000`                                           | Per-controller TCP/TLS connect timeout in milliseconds |
| `AD_READ_TIMEOUT_MS`    | `10000`                                          | LDAP bind/read timeout in milliseconds |
| `AD_TRUSTSTORE`         | *(empty)*                                        | Path to a PKCS12/JKS truststore holding internal CA or DC certificates |
| `AD_TRUSTSTORE_PASSWORD`| *(empty)*                                        | Truststore password |
| `AD_TRUSTSTORE_TYPE`    | `PKCS12`                                         | Truststore type (`PKCS12` or `JKS`) |
| `AD_VERIFY_HOSTNAME`    | `true`                                           | Verify certificate hostname (`false` is allowed behind load balancers only when `AD_TRUSTSTORE` is set) |
| `AD_VERIFY_CERTIFICATE` | `true`                                           | `false` accepts any LDAPS certificate without verification (logs a startup warning) |

### URL format — important

Path suffixes are appended automatically — never include them in the env vars:

| Variable | SDK appends | Correct value example |
|---|---|---|
| `AI_BASE_URL` | `/chat/completions` | `https://api.arvancloud.ir/ai/v1` |
| `AI_EMBEDDING_BASE_URL` (OpenAI-compatible) | `/embeddings` | `https://api.arvancloud.ir/ai/v1` |
| `AI_EMBEDDING_BASE_URL` (Ollama) | `/api/embed` | `http://localhost:11434` |
| `OLLAMA_BASE_URL` | `/api/embed` | `http://localhost:11434` |

**OpenAI-compatible URLs must end with `/v1`.** Ollama URLs must be host + port only — no path.

Common mistakes:
```bash
# Wrong — includes the path
AI_EMBEDDING_BASE_URL=http://localhost:11434/api/embeddings   # → 404

# Wrong — missing /v1
AI_BASE_URL=https://api.arvancloud.ir/ai                      # → 404

# Correct
AI_EMBEDDING_BASE_URL=http://localhost:11434
AI_BASE_URL=https://api.arvancloud.ir/ai/v1
```

## RAG (Retrieval-Augmented Generation)

### How it works

1. Documents are uploaded directly through the Admin Panel (`/admin/documents`) — or inserted externally — and embedded into PostgreSQL via pgVector (`vector_store` table).
2. When a user sends a message to a RAG-enabled chatbot, the system embeds the last few user turns and retrieves matching chunks authorized for that chatbot.
3. Retrieved chunks are injected into the LLM system prompt, and grounded **source citation pills** (`filename • page/chunk` with expandable excerpt preview) are rendered beneath the assistant's reply.

### In-App Document Upload (`data/`), Sequential Apache Tika 4.1 Queue & Per-Chatbot Scoping

Administrators (`ROLE_ADMIN`) and Department Administrators (`ROLE_DEPT_ADMIN`) can upload and manage RAG documents directly at **`/admin/documents`**:

1. **Local Disk Storage (`./data`):**
   - Uploaded files are streamed onto local disk under `data/documents/<uuid>/<filename>` (configured via `APP_DATA_DIR`, default `./data`, excluded in `.gitignore` and `.dockerignore`, and volume-mounted in `deploy/docker/app/docker-compose.yml`).
   - Deleting a document from `/admin/documents` removes its vector chunks from `vector_store`, deletes its physical file from `data/`, and deletes its database record.
2. **Strict Single-File FIFO Queue & Automatic Tika Outage Recovery:**
   - All uploads enter a **single-threaded FIFO queue (`rag-tika-fifo-worker`)** protected by a mutual-exclusion lock so **at most one file is sent to Apache Tika at any time**. When multiple users upload multiple files concurrently, they are processed **strictly one by one in turn**.
   - If the Apache Tika containers are offline, restarting, or temporarily saturated (`HTTP 429`), documents are **never marked failed** — they remain in **`QUEUED`** status and the background scheduler automatically retries every `TIKA_RETRY_DELAY_SECONDS` (default `15s`), indexing the backlog in order as soon as Tika comes back online.
3. **Smart Two-Lane Extraction & Persian PDF Quality Repair:**
   - **Direct UTF-8 Fast Path:** Plain-text files (`.txt`, `.md`, `.csv`, `.tsv`, `.json`, `.log`, `.yml`) are read directly from disk without requiring Tika.
   - **Text Lane (`tika-text:9998`):** Word, Excel, PowerPoint, OpenDocument, RTF, and digital-text PDFs. Visual-order **reversed Persian PDF text layers** are detected via lexical scoring and repaired in memory without OCR overhead.
   - **OCR Lane (`tika-ocr:9999`):** Images (`.png`, `.jpg`, `.tiff`, `.webp`) and scanned or corrupted-font (`GARBAGE`) PDFs are automatically routed to Tesseract OCR (`fas+eng`).
4. **Per-Document Chatbot Assignment:**
   - Each uploaded file can be marked **Global / Shared** (searchable by all RAG-enabled chatbots) or restricted to **one or multiple specific chatbots**. Re-assigning chatbots on an existing file updates its vector scope cleanly.

## Hierarchical Organizational Departments

Organizational departments (`/admin/departments`) support **multi-level parent/child hierarchies** (`parent_id`):

- **Example structure:** `Information Technology (IT)` → `Helpdesk`, `Network & Infrastructure`, `Cybersecurity`.
- **Downward Access Inheritance:**
  - Users assigned to a **parent department** (e.g., `IT`) automatically inherit access to chatbots of `IT` **and all of its child/descendant sub-departments** (`IT › Helpdesk`, `IT › Network & Infrastructure`, etc.).
  - Department Administrators (`ROLE_DEPT_ADMIN`) assigned to `IT` likewise inherit management permissions over chatbots and RAG documents across `IT` and all its sub-departments.
  - Conversely, users assigned only to a child department (`Helpdesk`) can only access `Helpdesk` (and any sub-units beneath `Helpdesk`), never parent-only or sibling departments.
- **Cycle & Deletion Guards:** Circular parent assignments are blocked automatically, and parent departments with active sub-departments cannot be deleted until their sub-departments are reassigned or removed.

### Document metadata and filtering

Each document stored in pgVector has a `metadata` field (PostgreSQL `jsonb` type). To control which chatbot can access which documents, set the `chatbot_id` field in metadata when embedding.

**Both formats are accepted:**

```json
// String (comma-separated)
{"chatbot_id": "hr,safety,finance"}

// JSON array
{"chatbot_id": ["hr", "safety", "finance"]}
```

Documents with **no `chatbot_id` field** (empty metadata `{}`) are treated as **shared/global** — every chatbot can search them.

### Chatbot RAG filter key

In the admin panel, the **RAG Filter Key** field on each chatbot is a comma-separated list of tags. For example: `hr,safety`.

| ragFilterKey value | Behavior |
|--------------------|----------|
| *(empty)*          | Search **all** documents — no filtering |
| `hr`               | Search documents where `chatbot_id` contains `hr`, plus all untagged documents |
| `hr,safety`        | Search documents where `chatbot_id` contains `hr` OR `safety`, plus all untagged documents |

### Storing documents in pgVector

The `vector_store` table has these columns: `id` (uuid), `content` (text), `metadata` (jsonb), `embedding` (vector).

Insert documents directly via SQL after generating embeddings:

```sql
INSERT INTO vector_store (id, content, metadata, embedding)
VALUES (gen_random_uuid(), 'document text here', '{"chatbot_id": "hr"}', '[0.1, 0.2, ...]');
```

Or update existing documents that have empty metadata:

```sql
UPDATE vector_store
SET metadata = '{"chatbot_id": "hr"}'::jsonb
WHERE metadata = '{}'::jsonb;
```

### Embedding documents with n8n

You can automate the ingestion pipeline using [n8n](https://n8n.io). The workflow below downloads a PDF, splits it into overlapping chunks, embeds each chunk via the embedding API, and inserts the result into `vector_store`.

**Workflow steps:**

```
Manual Trigger
  → Download a File   (HTTP GET — fetch the PDF from a URL)
  → Extract from File (PDF → plain text)
  → Create chunks     (JS: 800-char chunks, 100-char overlap)
  → Loop Over Items
      → Embedding a chunk  (POST to embedding API)
      → Prepare data       (format content + metadata + embedding vector)
      → Insert data        (INSERT INTO vector_store)
      → (back to loop)
```

**Key settings to adjust before running:**

| Node | What to set |
|------|-------------|
| Download a File | URL of the PDF to ingest |
| Embedding a chunk → Authorization header | Your embedding API key (`apikey ...` or `Bearer ...`) |
| Embedding a chunk → `model` | Your embedding model name |
| Embedding a chunk → `dimensions` | Must match `PGVECTOR_DIMENSIONS` (default `1024`) |
| Prepare data → `chatbot_id` | Tags that control which chatbots can search this document |
| Insert data | PostgreSQL credentials pointing to `chatbot_db` |

**Metadata in the Prepare data node:**

```javascript
return {
  content: content,
  metadata: {
    chatbot_id: ["hr", "contract"],  // JSON array — supported natively
    source: "my-file.pdf"
  },
  embedding: `[${embedding.join(',')}]`
};
```

<details>
<summary>Import this workflow into n8n (click to expand JSON)</summary>

```json
{
  "name": "Embed PDF into pgVector",
  "nodes": [
    {
      "parameters": {},
      "type": "n8n-nodes-base.manualTrigger",
      "typeVersion": 1,
      "position": [160, -16],
      "id": "30d78f2c-417e-45af-9c60-8d8004df4d35",
      "name": "When clicking Execute workflow"
    },
    {
      "parameters": {
        "operation": "pdf",
        "options": {}
      },
      "type": "n8n-nodes-base.extractFromFile",
      "typeVersion": 1.1,
      "position": [528, -192],
      "id": "bb3cd1de-3086-4644-bf2d-b43c95f657a8",
      "name": "Extract from File"
    },
    {
      "parameters": {
        "options": {}
      },
      "type": "n8n-nodes-base.splitInBatches",
      "typeVersion": 3,
      "position": [448, 48],
      "id": "f1af8f5b-6db9-460b-afad-82effc5d5e79",
      "name": "Loop Over Items"
    },
    {
      "parameters": {
        "url": "file url...",
        "options": {}
      },
      "type": "n8n-nodes-base.httpRequest",
      "typeVersion": 4.4,
      "position": [352, -192],
      "id": "0b423142-8f2d-4ae4-ab45-6c03204a6a75",
      "name": "Download a File"
    },
    {
      "parameters": {
        "jsCode": "const text = $input.first().json.text;\n\nconst chunkSize = 800;\nconst overlap = 100;\n\nconst items = [];\n\nfor (let i = 0; i < text.length; i += (chunkSize - overlap)) {\n  const chunk = text.substring(i, i + chunkSize);\n\n  if (chunk.trim()) {\n    items.push({\n      json: {\n        chunk,\n        chunkIndex: items.length\n      }\n    });\n  }\n}\n\nreturn items;"
      },
      "type": "n8n-nodes-base.code",
      "typeVersion": 2,
      "position": [704, -192],
      "id": "4b2ad51f-fde4-419c-a781-12b3122a4ef8",
      "name": "Create chunks"
    },
    {
      "parameters": {
        "method": "POST",
        "url": "embed model...",
        "sendHeaders": true,
        "headerParameters": {
          "parameters": [
            {
              "name": "Authorization",
              "value": "apikey YOUR_KEY_HERE"
            }
          ]
        },
        "sendBody": true,
        "specifyBody": "json",
        "jsonBody": "={\n  \"model\": \"your-embedding-model\",\n  \"input\": {{ JSON.stringify($json.chunk) }},\n  \"dimensions\": 1024\n}",
        "options": {}
      },
      "type": "n8n-nodes-base.httpRequest",
      "typeVersion": 4.4,
      "position": [672, 64],
      "id": "5bc75988-1e41-455d-8c0e-ea0085379f5b",
      "name": "Embedding a chunk"
    },
    {
      "parameters": {
        "mode": "runOnceForEachItem",
        "jsCode": "const content = $('Loop Over Items').item.json.chunk;\nconst embedding = $json.data[0].embedding;\n\nreturn {\n  content: content,\n  metadata: {\n    chatbot_id: [\"hr\", \"contract\"],\n    source: \"my-file.pdf\"\n  },\n  embedding: `[${embedding.join(',')}]`\n};"
      },
      "type": "n8n-nodes-base.code",
      "typeVersion": 2,
      "position": [880, 64],
      "id": "1b5c150c-78db-4737-afbc-23d425d80e63",
      "name": "Prepare data for database"
    },
    {
      "parameters": {
        "schema": { "__rl": true, "mode": "list", "value": "public" },
        "table": { "__rl": true, "value": "vector_store", "mode": "list", "cachedResultName": "vector_store" },
        "columns": {
          "mappingMode": "defineBelow",
          "value": {
            "content": "={{ $json.content }}",
            "metadata": "={{ $json.metadata }}",
            "embedding": "={{ $json.embedding }}"
          },
          "matchingColumns": ["id"],
          "schema": [
            { "id": "id", "displayName": "id", "required": false, "defaultMatch": true, "display": true, "type": "string", "canBeUsedToMatch": true },
            { "id": "content", "displayName": "content", "required": false, "defaultMatch": false, "display": true, "type": "string", "canBeUsedToMatch": true },
            { "id": "metadata", "displayName": "metadata", "required": false, "defaultMatch": false, "display": true, "type": "object", "canBeUsedToMatch": true },
            { "id": "embedding", "displayName": "embedding", "required": false, "defaultMatch": false, "display": true, "type": "string", "canBeUsedToMatch": true }
          ]
        },
        "options": {}
      },
      "type": "n8n-nodes-base.postgres",
      "typeVersion": 2.6,
      "position": [1056, 64],
      "id": "a9a5a2bb-bfd0-4603-81a0-902376364308",
      "name": "Insert data"
    }
  ],
  "connections": {
    "When clicking Execute workflow": { "main": [[{ "node": "Download a File", "type": "main", "index": 0 }]] },
    "Download a File": { "main": [[{ "node": "Extract from File", "type": "main", "index": 0 }]] },
    "Extract from File": { "main": [[{ "node": "Create chunks", "type": "main", "index": 0 }]] },
    "Create chunks": { "main": [[{ "node": "Loop Over Items", "type": "main", "index": 0 }]] },
    "Loop Over Items": { "main": [[], [{ "node": "Embedding a chunk", "type": "main", "index": 0 }]] },
    "Embedding a chunk": { "main": [[{ "node": "Prepare data for database", "type": "main", "index": 0 }]] },
    "Prepare data for database": { "main": [[{ "node": "Insert data", "type": "main", "index": 0 }]] },
    "Insert data": { "main": [[{ "node": "Loop Over Items", "type": "main", "index": 0 }]] }
  },
  "settings": { "executionOrder": "v1" }
}
```

To import: open n8n → **Workflows** → **Import from file / clipboard** → paste the JSON above.

</details>

If you are using **Ollama for embeddings**, the workflow below uses the local Ollama API instead of a cloud endpoint — no API key required.
It also includes **Farsi text normalization** (Arabic letter unification, diacritic removal, ZWNJ cleanup) and **sentence-aware chunking** for better retrieval quality on Persian documents.

Key differences from the OpenAI-compatible workflow:

| | OpenAI-compatible | Ollama |
|---|---|---|
| Embedding URL | `https://your-api/v1/embeddings` | `http://localhost:11434/api/embeddings` |
| Request field | `"input"` | `"prompt"` |
| Response field | `$json.data[0].embedding` | `$json.embedding` |
| Authorization | required | not needed |
| Chunking | character-based | sentence-aware + Farsi normalization |

<details>
<summary>Import Ollama workflow into n8n (click to expand JSON)</summary>

```json
{
  "nodes": [
    {
      "parameters": {},
      "type": "n8n-nodes-base.manualTrigger",
      "typeVersion": 1,
      "position": [160, -16],
      "id": "4c1be6c1-2afe-4ab1-b61e-613164224488",
      "name": "When clicking 'Execute workflow'"
    },
    {
      "parameters": {
        "operation": "pdf",
        "options": {}
      },
      "type": "n8n-nodes-base.extractFromFile",
      "typeVersion": 1.1,
      "position": [528, -192],
      "id": "ac8fddff-26bd-4b2e-aa15-ca262b1adcfd",
      "name": "Extract from File"
    },
    {
      "parameters": {
        "options": {}
      },
      "type": "n8n-nodes-base.splitInBatches",
      "typeVersion": 3,
      "position": [448, 48],
      "id": "662ec191-f0bd-4845-a450-e432bce09f0f",
      "name": "Loop Over Items"
    },
    {
      "parameters": {
        "url": "https://drive.google.com/uc?export=download&id=...",
        "options": {}
      },
      "type": "n8n-nodes-base.httpRequest",
      "typeVersion": 4.4,
      "position": [352, -192],
      "id": "68fa1261-b333-4fea-abc4-6dd45587eb97",
      "name": "Download a File"
    },
    {
      "parameters": {
        "jsCode": "const text = $input.first().json.text;\n\nconst CHUNK_SIZE = 500;   // characters — lower this for more precise matching\nconst OVERLAP = 80;\n\n// ---------- Farsi normalization ----------\nfunction normalizeFarsi(input) {\n  if (!input) return \"\";\n  return input\n    // Arabic letters → Farsi\n    .replace(/ك/g, \"ک\")\n    .replace(/[يىئ]/g, \"ی\")            // Arabic yeh, alef maksura, yeh with hamza\n    .replace(/ة/g, \"ه\")               // teh marbuta\n    .replace(/[أإآ]/g, \"ا\")           // alef variants with hamza\n    .replace(/ؤ/g, \"و\")\n    .replace(/\\u0640/g, \"\")           // tatweel (kashida ـ)\n    // remove diacritics / harakat\n    .replace(/[\\u064B-\\u0652\\u0670\\u0653-\\u0655]/g, \"\")\n    // Arabic digits → Farsi (Latin digits left untouched for technical names)\n    .replace(/[\\u0660-\\u0669]/g, d => String.fromCharCode(d.charCodeAt(0) - 0x0660 + 0x06F0))\n    // normalize ZWNJ: trim spaces around it and collapse repeats\n    .replace(/[ \\t]*\\u200C[ \\t]*/g, \"\\u200C\")\n    .replace(/\\u200C{2,}/g, \"\\u200C\")\n    // collapse whitespace (except newlines)\n    .replace(/[^\\S\\n]+/g, \" \")\n    .trim();\n}\n// -----------------------------------------\n\nconst clean = normalizeFarsi(text);\n\n// Sentence boundaries: period, Farsi/Latin question & exclamation, ellipsis, semicolon, newline\nconst sentences = clean\n  .split(/(?<=[.!?؟…؛\\n])\\s*/)\n  .map(s => s.trim())\n  .filter(Boolean);\n\nconst items = [];\nlet chunk = \"\";\n\nconst push = (c) => {\n  const t = c.trim();\n  if (t) items.push(t);\n};\n\nfor (const s of sentences) {\n  // Force-split a sentence longer than the chunk size\n  if (s.length > CHUNK_SIZE) {\n    push(chunk);\n    chunk = \"\";\n    for (let i = 0; i < s.length; i += CHUNK_SIZE - OVERLAP) {\n      push(s.slice(i, i + CHUNK_SIZE));\n    }\n    continue;\n  }\n\n  if ((chunk + \" \" + s).length > CHUNK_SIZE) {\n    push(chunk);\n    chunk = chunk.slice(-OVERLAP) + \" \" + s;  // carry overlap\n  } else {\n    chunk = chunk ? chunk + \" \" + s : s;\n  }\n}\npush(chunk);\n\n// Output with metadata\nreturn items.map((chunk, index) => ({\n  json: { chunk, index, length: chunk.length }\n}));"
      },
      "type": "n8n-nodes-base.code",
      "typeVersion": 2,
      "position": [704, -192],
      "id": "0f7104f7-2eeb-4c74-af25-828c4b64efd5",
      "name": "Create chunks"
    },
    {
      "parameters": {
        "method": "POST",
        "url": "http://localhost:11434/api/embeddings",
        "sendHeaders": true,
        "headerParameters": {
          "parameters": [{}]
        },
        "sendBody": true,
        "specifyBody": "json",
        "jsonBody": "={\n  \"model\": \"bge-m3\",\n  \"prompt\": {{ JSON.stringify($json.chunk) }}\n}",
        "options": {}
      },
      "type": "n8n-nodes-base.httpRequest",
      "typeVersion": 4.4,
      "position": [704, 48],
      "id": "48222cdb-2376-49cf-98d6-0b463f9fe73c",
      "name": "Embedding a chunk",
      "executeOnce": true
    },
    {
      "parameters": {
        "mode": "runOnceForEachItem",
        "jsCode": "\n\nconst content = $('Loop Over Items').item.json.chunk\n\nconst embedding = $json.embedding;\n\nreturn {\n  content: content,\n   metadata: {\n    chatbot_id: [\"contract\", \"hr\"],\n    source: \"my-file.pdf\"\n  },\n  embedding: `[${embedding.join(',')}]`\n};"
      },
      "type": "n8n-nodes-base.code",
      "typeVersion": 2,
      "position": [912, 48],
      "id": "595c96b5-d6d1-44b1-a31c-e1db39aa6916",
      "name": "Prepare data for database"
    },
    {
      "parameters": {
        "schema": { "__rl": true, "mode": "list", "value": "public" },
        "table": { "__rl": true, "value": "vector_store", "mode": "list", "cachedResultName": "vector_store" },
        "columns": {
          "mappingMode": "defineBelow",
          "value": {
            "content": "={{ $json.content }}",
            "metadata": "={{ $json.metadata }}",
            "embedding": "={{ $json.embedding }}"
          },
          "matchingColumns": ["id"],
          "schema": [
            { "id": "id", "displayName": "id", "required": false, "defaultMatch": true, "display": true, "type": "string", "canBeUsedToMatch": true, "removed": false },
            { "id": "content", "displayName": "content", "required": false, "defaultMatch": false, "display": true, "type": "string", "canBeUsedToMatch": true },
            { "id": "metadata", "displayName": "metadata", "required": false, "defaultMatch": false, "display": true, "type": "object", "canBeUsedToMatch": true },
            { "id": "embedding", "displayName": "embedding", "required": false, "defaultMatch": false, "display": true, "type": "string", "canBeUsedToMatch": true }
          ],
          "attemptToConvertTypes": false,
          "convertFieldsToString": false
        },
        "options": {}
      },
      "type": "n8n-nodes-base.postgres",
      "typeVersion": 2.6,
      "position": [1120, 48],
      "id": "39210496-dcfb-4579-aaa9-30ddc998207f",
      "name": "Insert data"
    }
  ],
  "connections": {
    "When clicking 'Execute workflow'": { "main": [[{ "node": "Download a File", "type": "main", "index": 0 }]] },
    "Download a File": { "main": [[{ "node": "Extract from File", "type": "main", "index": 0 }]] },
    "Extract from File": { "main": [[{ "node": "Create chunks", "type": "main", "index": 0 }]] },
    "Create chunks": { "main": [[{ "node": "Loop Over Items", "type": "main", "index": 0 }]] },
    "Loop Over Items": { "main": [[], [{ "node": "Embedding a chunk", "type": "main", "index": 0 }]] },
    "Embedding a chunk": { "main": [[{ "node": "Prepare data for database", "type": "main", "index": 0 }]] },
    "Prepare data for database": { "main": [[{ "node": "Insert data", "type": "main", "index": 0 }]] },
    "Insert data": { "main": [[{ "node": "Loop Over Items", "type": "main", "index": 0 }]] }
  },
  "settings": { "executionOrder": "v1" }
}
```

**Key settings to adjust before running:**

| Node | What to set |
|------|-------------|
| Download a File | URL of the PDF to ingest |
| Embedding a chunk → `url` | Ollama base URL if not running locally (default: `http://localhost:11434/api/embeddings`) |
| Embedding a chunk → `model` | Your pulled Ollama embedding model (e.g. `bge-m3`, `nomic-embed-text`, `mxbai-embed-large`) |
| Create chunks → `CHUNK_SIZE` | Characters per chunk (default: 500) |
| Prepare data → `chatbot_id` | Tags that control which chatbots can search this document |
| Insert data | PostgreSQL credentials pointing to `chatbot_db` |

> Make sure `PGVECTOR_DIMENSIONS` matches your model's output dimension (e.g. `bge-m3` → 1024, `nomic-embed-text` → 768).

To import: open n8n → **Workflows** → **Import from file / clipboard** → paste the JSON above.

</details>

## LLM Configuration

There are two independent LLM concerns in this application:

- **Chat model** — answers user messages; configured per-chatbot in the admin panel
- **Embedding model** — converts text to vectors for RAG; configured globally via env vars

---

### Chat model — per-chatbot providers

Each chatbot in the admin panel has an **LLM Provider** dropdown with three options:

| Provider | What it does |
|---|---|
| **GLOBAL** | Uses the shared endpoint defined in `AI_BASE_URL` / `AI_API_KEY` / `AI_CHAT_MODEL` |
| **OPENAI_COMPATIBLE** | Uses a custom endpoint specified in the chatbot's own Base URL / API Key / Model fields |
| **OLLAMA** | Connects to a local or remote Ollama server using the chatbot's URL and model fields |

For **GLOBAL** chatbots, configure the shared endpoint with these env vars:

```bash
AI_BASE_URL=https://api.arvancloud.ir/ai/v1   # must end with /v1
AI_API_KEY=apikey 283de96a-...               # your key (see API key format below)
AI_CHAT_MODEL=DeepSeek-R1-distill-qwen-32b   # exact model name from the provider
AI_MAX_TOKENS=3000                            # max tokens per response (default: 3000)
AI_TEMPERATURE=0.7                            # 0 = deterministic, 1 = creative (default: 0.7)
```

For **OLLAMA** chatbots, configure the default Ollama server:

```bash
OLLAMA_BASE_URL=http://localhost:11434   # Ollama server address (default: localhost:11434)
OLLAMA_MODEL=llama3                      # default model if not set per-chatbot
```

Each chatbot with provider **OPENAI_COMPATIBLE** or **OLLAMA** can override all fields (URL, key, model)
directly in the admin panel — no env vars needed for those specific chatbots.

---

### API key format

The app supports multiple Authorization header formats. Store the **full value** in the API Key field:

| Provider | Format | Example |
|---|---|---|
| ArvanCloud | `apikey <key>` | `apikey 283de96a-b069-565e-bcf6-...` |
| Standard OpenAI / OpenAI-compatible | bare key | `sk-proj-...` |
| Explicit Bearer | `Bearer <key>` | `Bearer sk-proj-...` |

A bare key without a prefix is automatically sent as `Bearer <key>`.

---

### Embedding model (Ollama, vLLM, or OpenAI-Compatible)

The embedding model is configured **globally** via environment variables (or `application.properties`) because every vector stored and queried in PostgreSQL's `vector_store` table must share the **same embedding model and fixed vector dimension (`PGVECTOR_DIMENSIONS`)**.

Select the backend with `AI_EMBEDDING_PROVIDER`:

#### Option A — Ollama (Recommended for Local Persian & Multilingual RAG)

Multilingual **`bge-m3`** (`1024` dimensions) provides strong Persian + English retrieval accuracy on modest hardware. **`nomic-embed-text`** (`768` dimensions) is an even lighter alternative.

1. Pull the embedding model in Ollama:
   ```bash
   ollama pull bge-m3
   ```
2. Configure the application environment variables:
   ```bash
   AI_EMBEDDING_PROVIDER=OLLAMA
   AI_EMBEDDING_BASE_URL=http://localhost:11434   # optional — falls back to OLLAMA_BASE_URL
   AI_EMBEDDING_MODEL=bge-m3
   PGVECTOR_DIMENSIONS=1024
   ```

> **URL rule for `OLLAMA`:** Provide **only `http://host:port`** (or `http://host.docker.internal:11434` when the app runs in Docker). Do **not** append `/v1`, `/api/embed`, or `/api/embeddings` — Spring AI appends `/api/embed` automatically.

Common Ollama embedding models and their exact dimensions:

| Model | `PGVECTOR_DIMENSIONS` | Notes |
|---|---|---|
| `bge-m3` | `1024` | Best multilingual & Persian retrieval accuracy |
| `mxbai-embed-large` | `1024` | High quality (primarily English) |
| `nomic-embed-text` | `768` | Fast, small memory footprint |
| `all-minilm` | `384` | Ultra-lightweight CPU model |

---

#### Option B — vLLM (or Local OpenAI-Compatible Embedding Server such as TEI / LocalAI)

If you serve an embedding model via **vLLM** (for example on port `8001`):

```bash
# Example vLLM embedding server command
vllm serve BAAI/bge-m3 --task embed --port 8001
```

Configure the application to use `OPENAI_COMPATIBLE`:

```bash
AI_EMBEDDING_PROVIDER=OPENAI_COMPATIBLE
AI_EMBEDDING_BASE_URL=http://localhost:8001/v1   # MUST end with /v1
AI_EMBEDDING_API_KEY=EMPTY                       # any non-empty placeholder if vLLM has no auth
AI_EMBEDDING_MODEL=BAAI/bge-m3
PGVECTOR_DIMENSIONS=1024
```

> **URL rule for `OPENAI_COMPATIBLE`:** `AI_EMBEDDING_BASE_URL` **must end with `/v1`** so the client sends requests to `/v1/embeddings`.

---

#### Option C — Cloud OpenAI-Compatible / ArvanCloud

```bash
AI_EMBEDDING_PROVIDER=OPENAI_COMPATIBLE
AI_EMBEDDING_BASE_URL=https://api.arvancloud.ir/ai/v1
AI_EMBEDDING_API_KEY=apikey 283de96a-...
AI_EMBEDDING_MODEL=Embedding-3-Small
PGVECTOR_DIMENSIONS=1024
```

*(If `AI_EMBEDDING_BASE_URL` or `AI_EMBEDDING_API_KEY` is left blank in `OPENAI_COMPATIBLE` mode, it falls back to `AI_BASE_URL` / `AI_API_KEY`.)*

> **Important — Changing `PGVECTOR_DIMENSIONS` Later:**
> `PGVECTOR_DIMENSIONS` must match the exact vector length produced by `AI_EMBEDDING_MODEL`. If the `vector_store` table was already created with a different dimension (e.g., `1024`) and you switch to a model with another dimension (e.g., `768`), run `DROP TABLE IF EXISTS vector_store;` once in PostgreSQL so Spring AI recreates the table with the new dimension on startup, then click **Re-index** on your documents in `/admin/documents`.

---

### Common configuration scenarios

**Scenario 1 — ArvanCloud for both chat and embedding:**
```bash
AI_BASE_URL=https://api.arvancloud.ir/ai/v1
AI_API_KEY=apikey 283de96a-...
AI_CHAT_MODEL=DeepSeek-R1-distill-qwen-32b

AI_EMBEDDING_PROVIDER=OPENAI_COMPATIBLE
AI_EMBEDDING_BASE_URL=https://api.arvancloud.ir/ai/v1
AI_EMBEDDING_API_KEY=apikey 283de96a-...
AI_EMBEDDING_MODEL=Embedding-3-Small
PGVECTOR_DIMENSIONS=1024
```

**Scenario 2 — Ollama for everything (fully local, offline):**
```bash
OLLAMA_BASE_URL=http://localhost:11434
OLLAMA_MODEL=llama3

AI_EMBEDDING_PROVIDER=OLLAMA
AI_EMBEDDING_MODEL=nomic-embed-text
PGVECTOR_DIMENSIONS=768
```

**Scenario 3 — Cloud chat + local Ollama embeddings:**
```bash
AI_BASE_URL=https://api.openai.com/v1
AI_API_KEY=sk-proj-...
AI_CHAT_MODEL=gpt-4o-mini

AI_EMBEDDING_PROVIDER=OLLAMA
AI_EMBEDDING_MODEL=nomic-embed-text
PGVECTOR_DIMENSIONS=768
```

## Project Structure

```
private-chatbot/
├── src/
│   ├── main/
│   │   ├── java/com/hnp/privatechatbot/
│   │   │   ├── PrivateChatbotApplication.java
│   │   │   ├── config/
│   │   │   │   ├── AppConfig.java           — beans: PasswordEncoder, default ChatClient, EmbeddingModel
│   │   │   │   ├── SecurityConfig.java      — Spring Security, form login, CSRF
│   │   │   │   └── DataInitializer.java     — seeds roles and default admin user
│   │   │   ├── entity/                      — JPA entities
│   │   │   │   ├── User.java
│   │   │   │   ├── Role.java
│   │   │   │   ├── Department.java
│   │   │   │   ├── ChatBot.java             — LlmProvider enum + per-bot override fields + ragFilterKey
│   │   │   │   ├── ChatSession.java
│   │   │   │   └── ChatMessage.java
│   │   │   ├── repository/                  — Spring Data JPA interfaces
│   │   │   ├── dto/
│   │   │   │   ├── ChatRequest.java
│   │   │   │   ├── ChatResponse.java
│   │   │   │   └── UserCreateRequest.java
│   │   │   ├── service/
│   │   │   │   ├── UserService.java         — UserDetailsService + user CRUD
│   │   │   │   ├── AdminService.java        — department + chatbot CRUD + stats
│   │   │   │   ├── ChatService.java         — session/message orchestration
│   │   │   │   └── LlmService.java          — per-chatbot ChatClient factory + RAG retrieval
│   │   │   └── controller/
│   │   │       ├── AuthController.java      — GET /login
│   │   │       ├── ChatController.java      — chat UI pages
│   │   │       ├── ChatApiController.java   — REST API for JS frontend
│   │   │       └── AdminController.java     — admin panel CRUD
│   │   └── resources/
│   │       ├── application.properties
│   │       ├── logback-spring.xml
│   │       ├── static/
│   │       │   ├── css/style.css
│   │       │   └── js/app.js
│   │       └── templates/
│   │           ├── fragments/navbar.html
│   │           ├── auth/login.html
│   │           ├── chat/index.html
│   │           └── admin/
│   │               ├── dashboard.html
│   │               ├── users.html
│   │               ├── departments.html
│   │               └── chatbots.html
│   └── test/
│       └── java/com/hnp/privatechatbot/
│           └── PrivateChatbotApplicationTests.java
├── deploy/
│   └── docker/
│       ├── db/             — PostgreSQL 18.7 + pgVector Docker Compose, init SQL, and .env.example
│       ├── app/            — Multi-stage Java 25 Dockerfile, application Compose, and .env.example
│       └── tools/
│           ├── vllm/       — Sample GPU vLLM OpenAI-compatible inference stack (.env.example + Compose)
│           └── tika/       — Two-lane Apache Tika 4.1 stack (text + Persian/English OCR, matching file-management)
├── ProdLogs/               — runtime logs (git-ignored)
│   └── ArchiveLog/         — daily compressed log archives
├── .dockerignore
├── pom.xml
├── AGENTS.md               — mandatory guidelines for AI coding agents / vibe coding
├── CLAUDE.md               — architecture reference & developer conventions
└── README.md
```

## API Endpoints

### Authentication
| Method | Path     | Description             |
|--------|----------|-------------------------|
| GET    | /login   | Login page              |
| POST   | /logout  | Logout (CSRF-protected) |

### Chat UI
| Method | Path                | Description                       |
|--------|---------------------|-----------------------------------|
| GET    | /chat               | Chat home (no bot selected)       |
| GET    | /chat/{chatbotId}   | Open bot; optional `?sessionId=X` |

### Chat REST & SSE API (consumed by frontend JS)
| Method | Path                            | Description |
|--------|---------------------------------|-------------|
| POST   | /api/chat/stream                | Real-time SSE token stream (`meta`, `citations`, `token`, `done`, `error`); supports `?regenerate=true` |
| POST   | /api/chat/send                  | Synchronous JSON message send; creates session if needed |
| POST   | /api/chat/session/new           | Create an empty session |
| PATCH  | /api/chat/session/{id}/rename   | Rename a conversation session |
| PATCH  | /api/chat/session/{id}/pin      | Pin or unpin a conversation session |
| GET    | /api/chat/sessions/search       | Search session titles and message contents |
| GET    | /api/chat/session/{id}/export   | Export a conversation as a UTF-8 Markdown file |
| DELETE | /api/chat/session/{id}          | Delete a session and its messages |

### Admin Panel (`ROLE_ADMIN` full access; `ROLE_DEPT_ADMIN` scoped to dashboard, chatbots & documents)
| Method | Path                            | Description |
|--------|---------------------------------|-------------|
| GET    | /admin                          | Dashboard with entity & token usage analytics |
| GET    | /admin/documents                | RAG Knowledge Base upload & per-chatbot assignment UI |
| GET    | /admin/documents/status         | Live JSON status polling for sequential Tika/embedding queue |
| POST   | /admin/documents/upload         | Upload files to `data/` and enqueue RAG extraction |
| POST   | /admin/documents/{id}/assign    | Update global or per-chatbot RAG scope |
| POST   | /admin/documents/{id}/reindex   | Re-queue document for extraction & embedding |
| POST   | /admin/documents/{id}/delete    | Delete vector chunks, `data/` file, and DB record |
| GET    | /admin/users                    | User management (`ROLE_ADMIN`) |
| POST   | /admin/users/create             | Create a user (`ROLE_ADMIN`) |
| POST   | /admin/users/{id}/toggle        | Enable/disable a user (`ROLE_ADMIN`) |
| GET    | /admin/departments              | Hierarchical department management (`ROLE_ADMIN`) |
| POST   | /admin/departments/save         | Create or update a department & optional parent (`ROLE_ADMIN`) |
| POST   | /admin/departments/{id}/delete  | Delete a leaf department (`ROLE_ADMIN`) |
| GET    | /admin/chatbots                 | Chatbot management |
| POST   | /admin/chatbots/save            | Create or update a chatbot (`ragEnabled`, `thinkingEnabled`, LLM config) |
| POST   | /admin/chatbots/{id}/toggle     | Enable/disable a chatbot |
| POST   | /admin/chatbots/{id}/delete     | Delete a chatbot |

## Logging

- **Active log:** `ProdLogs/app.log`
- **Daily archives:** `ProdLogs/ArchiveLog/app.YYYY-MM-DD.log.gz`
- Retention: 90 days / 2 GB maximum
- App-level logging at DEBUG (includes stacktraces on errors); root at INFO
- `ProdLogs/` is listed in `.gitignore` and will not be committed

## Building the Project & Docker Images (From Repository Root)

Every command below is designed to run **directly from the project root directory** (`private-chatbot/`) — **no `cd` into subdirectories is required**.

### 1. Build the Application JAR (`mvn clean package`)

Compile the project and produce the executable Spring Boot JAR (`target/private-chatbot-0.0.1-SNAPSHOT.jar`):

```bash
# Using installed Maven (or ./mvnw on Linux/macOS, .\mvnw.cmd on Windows)
mvn clean package

# Or skip tests for a faster packaging build
mvn clean package -DskipTests
```

To run the compiled JAR directly without Docker (requires Java 25+):

```bash
java -jar target/private-chatbot-0.0.1-SNAPSHOT.jar
```

---

### 2. Build the Application Docker Image (`docker build`)

Once `mvn clean package` has created `target/private-chatbot-*.jar`, build the application image directly from the **repository root** using `--target prebuilt` (this extracts Spring Boot layers from your pre-built `target/*.jar` into a minimal non-root Java 25 JRE image without running Maven or needing internet access inside Docker):

```bash
# Single-line command from project root (works in Bash, CMD, and PowerShell)
docker build --target prebuilt -f deploy/docker/app/Dockerfile -t private-chatbot:latest .
```

If using an internal / air-gapped registry mirror for the JRE base image:

```bash
docker build --target prebuilt --build-arg RUNTIME_IMAGE=registry.local/library/eclipse-temurin:25-jre-noble -f deploy/docker/app/Dockerfile -t private-chatbot:latest .
```

*(Optional — Full source build inside Docker when you have NOT run `mvn clean package` beforehand:)*

```bash
docker build -f deploy/docker/app/Dockerfile -t private-chatbot:latest .
```

---

### 3. Build the Apache Tika (Persian OCR + JPEG 2000) Docker Image (`docker build`)

Build the custom Apache Tika 4.1 image (bundling `tesseract-ocr-fas` Persian OCR and `jai-imageio-jpeg2000` for scanned PDFs) directly from the **repository root** without changing directories:

```bash
# Single-line command from project root (works in Bash, CMD, and PowerShell)
docker build -f deploy/docker/tools/tika/Dockerfile -t private-chatbot/tika:4.1.0-1-fas deploy/docker/tools/tika
```

Verify that both Persian (`fas`) and English (`eng`) OCR languages are installed in the built image:

```bash
docker run --rm --entrypoint tesseract private-chatbot/tika:4.1.0-1-fas --list-langs
```

---

### 4. Export & Load Images for Air-Gapped Servers (`docker save` / `docker load`)

To move both built images to an isolated offline server:

```bash
# On the build machine (from project root)
docker save -o private-chatbot-app.tar private-chatbot:latest
docker save -o private-chatbot-tika.tar private-chatbot/tika:4.1.0-1-fas

# On the air-gapped target server
docker load -i private-chatbot-app.tar
docker load -i private-chatbot-tika.tar
```

---

## Docker Deployment (`deploy/docker`)

All Compose stacks under `deploy/docker/` can also be started **directly from the project root** without `cd`:

1. **Database — PostgreSQL 18.7 + pgVector (`deploy/docker/db/`):**
   ```bash
   cp deploy/docker/db/.env.example deploy/docker/db/.env
   docker compose -f deploy/docker/db/docker-compose.yml --env-file deploy/docker/db/.env up -d
   ```

2. **Application (`deploy/docker/app/`):**
   - Start using the `private-chatbot:latest` image you built above with `docker build` (or loaded via `docker load`):
   ```bash
   cp deploy/docker/app/.env.example deploy/docker/app/.env
   docker compose -f deploy/docker/app/docker-compose.yml --env-file deploy/docker/app/.env up -d --no-build
   ```
   - Or run directly with `docker run`:
   ```bash
   docker run -d \
     --name private-chatbot-app \
     --network private-chatbot-net \
     -p 8081:8081 \
     -v "$(pwd)/ProdLogs:/app/ProdLogs" \
     -e DB_URL=jdbc:postgresql://private-chatbot-db:5432/chatbot_db \
     -e DB_USERNAME=postgres \
     -e DB_PASSWORD=change_me_strong_password \
     -e AI_BASE_URL=http://host.docker.internal:8001/v1 \
     -e AI_API_KEY=changeme \
     -e AI_CHAT_MODEL=Llama-4-Maverick-17B-128E-Instruct-FP8 \
     --add-host=host.docker.internal:host-gateway \
     private-chatbot:latest
   ```

3. **Companion AI & Extraction Tools (`deploy/docker/tools/`):**
   - **Apache Tika 4.1 Text & Persian/English OCR (`deploy/docker/tools/tika/`):** Uses the `private-chatbot/tika:4.1.0-1-fas` image built in Step 3 (`tika-text` on `:9998`, `tika-ocr` on `:9999`). See [`deploy/docker/tools/tika/README.md`](./deploy/docker/tools/tika/README.md) for details.
     ```bash
     cp deploy/docker/tools/tika/.env.example deploy/docker/tools/tika/.env
     docker compose -f deploy/docker/tools/tika/docker-compose.yml --env-file deploy/docker/tools/tika/.env up -d --no-build
     ```
   - **Local vLLM GPU Inference Server (`deploy/docker/tools/vllm/`):**
     ```bash
     cp deploy/docker/tools/vllm/.env.example deploy/docker/tools/vllm/.env
     docker compose -f deploy/docker/tools/vllm/docker-compose.yml --env-file deploy/docker/tools/vllm/.env up -d
     ```

## Offline Deployment

Bootstrap CSS/JS and Bootstrap Icons are bundled as Maven WebJars — no internet connection is needed at runtime. WebJar resources are served at `/webjars/**` by Spring Boot automatically.

The Vazirmatn font is loaded from the system font stack (`Tahoma`, `Segoe UI`, `Arial` as fallbacks). If you want to use Vazirmatn in an offline environment:

1. Download the Vazirmatn woff2 files from the Vazirmatn GitHub releases.
2. Place them in `src/main/resources/static/fonts/`.
3. Add a `@font-face` rule to `static/css/style.css` pointing to `/fonts/Vazirmatn.woff2`.

## Active Directory & Authentication

Authentication supports both local database BCrypt passwords and Enterprise Active Directory (`ldap://` or `ldaps://`), configured via `app.auth.*` properties (or `AD_*` / `AUTH_*` environment variables):

```bash
AD_ENABLED=true
AD_DOMAIN=corp.example.com
AD_URL="ldaps://dc01.corp.example.com:636 ldaps://dc02.corp.example.com:636"
AD_TRUSTSTORE=/path/to/ad-truststore.p12
AD_TRUSTSTORE_PASSWORD=changeit
AD_TRUSTSTORE_TYPE=PKCS12
AD_VERIFY_HOSTNAME=true
AD_VERIFY_CERTIFICATE=true

AUTH_MAX_FAILED_ATTEMPTS=5
AUTH_LOCK_MINUTES=15
```

How authentication works when Active Directory is enabled:
1. **Provider chain:** `ActiveDirectoryCustomAuthenticationProvider` runs first, `DaoAuthenticationProvider` second. If Active Directory is unreachable, local accounts (such as `admin`) can still sign in seamlessly.
2. **Pre-provisioned accounts & `loginType`:** Active Directory verifies the user's password, while roles and department memberships come from the local `users` table. Each user has a **Login Type** configurable in the Admin Panel (`/admin/users`):
   - `0` — **Unrestricted (Any):** either Active Directory or local password.
   - `1` — **Local Only:** local database password only.
   - `2` — **Active Directory Only:** AD bind only (no local password required when creating the account).
3. **Brute-force lockout:** After `AUTH_MAX_FAILED_ATTEMPTS` consecutive wrong passwords for a username, sign-in is blocked for `AUTH_LOCK_MINUTES` minutes (admins can unlock locked users early from `/admin/users`).

## Security Notes

- Change the default admin password immediately after first login
- API keys are stored in the database in plaintext — use a secrets manager in production
- CSRF protection is enabled for all form submissions
- `/api/**` endpoints disable CSRF (the JS client sends the token via `X-XSRF-TOKEN` header)

## License

Private / internal use. Not for public distribution.
