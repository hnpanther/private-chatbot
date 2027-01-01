# Private Chatbot

A private, multi-department chatbot web application built with Spring Boot 4.2.0 and Spring AI 2.1.0.
Access is role- and department-based: users can only interact with chatbots assigned to their department.
Admins manage users, departments, and chatbots through a dedicated panel.

## Features

- **Real-time SSE token streaming** — word-by-word live response generation (`POST /api/chat/stream`) with server-side filtering of `<think>` and `<thought>` reasoning blocks, incremental Markdown/code rendering, **"Stop Generating"** abort control, and per-chatbot / per-turn **Thinking** and **RAG** toggles
- **In-app RAG Knowledge Base & Sequential Apache Tika 4.1 Queue** — multi-file drag-and-drop upload stored on local disk (`./data`, git-ignored), processed **one file at a time per application instance in priority order** via two-lane Apache Tika 4.1 (`tika-text:9998` + `tika-ocr:9999` Persian/English OCR with reversed/corrupted PDF repair); if Tika is temporarily offline, documents stay `QUEUED` and automatically index as soon as Tika comes back online
- **Unified Chatbot & Document Access Control (Users, Role Groups & Departments)** — Grant access to a chatbot for individual users, role groups, or organizational departments from one 4-tab console (`/admin/access`). Granted principals receive access to **all documents of that chatbot by default**, or can be restricted to selected document categories, individual documents, or a combination of both via a chatbot-scoped picker (`GET /admin/access/scope-options`) that lists only categories and files belonging to the selected chatbot. Also supports self-registration with display aliases, per-user enable/disable overrides, bulk `.xlsx` user import, and end-user support ticketing.
- **Hybrid retrieval** — Flyway V14 stores and indexes existing passage text and filenames in PostgreSQL. Keyword search and semantic ranking share the same chatbot permissions and result budget. Phone and identifier lookups use exact local matching and skip embeddings. Newly processed Excel workbooks keep separate rows. Reprocess older workbooks to restore records split across chunk boundaries.
- **Database reports** — answers from one external read-only PostgreSQL, SQL Server, Oracle or MySQL database through `SELECT` statements approved by an administrator. See [Database reports](#database-reports)
- **Native thinking controls** — the chatbot default and authorized per-turn override apply to synchronous and streaming requests. Ollama receives a Boolean `think` for switchable Qwen3 and DeepSeek-R1 models. OpenAI-compatible Qwen deployments use `LLM_QWEN_THINKING_MODE`. Fixed Thinking/Instruct variants and unrelated models receive no Qwen extension. Confirm the inference server and chat template support the chosen field.
- **Administrator diagnostics** — only `ROLE_ADMIN` receives retrieval methods and semantic similarity percentages in live chat, saved replies and chat audit. A grouped citation reports the highest cosine similarity for its selected passages. Exact and keyword matches alone have no semantic score. Older replies keep their original citations.
- **Short directory replies** — a simple phone ownership question can be answered locally from one authorized Excel row when the phone column and name are recognizable. Bots with custom system instructions still use the configured model. The direct answer includes only the name.
- **Grounded RAG source citations** — assistant replies display interactive source pills (`filename • page/chunk`) with expandable chunk snippet previews for authorized roles (`ROLE_ADMIN`, `ROLE_DEPT_ADMIN`, or custom groups with `CHAT_VIEW_CITATIONS`)
- **Granular Role Groups, Cloning & 3-Tier Token Quotas** — 3 built-in system groups (`ROLE_ADMIN` full access, `ROLE_DEPT_ADMIN` department-scoped chat, file, image and department tools, `ROLE_USER` pure chat only), one-click group cloning and custom permission groups (`/admin/roles`), chat session auditing (`/admin/chats`), and hierarchical daily/monthly token quotas (`User → Group → Global App Settings` at `/admin/settings`)
- **External pgVector & File Ingestion REST API + API Key Management** — external OCR/chunking/embedding pipelines can push physical files together with pre-computed vector embeddings via `/api/v1/external/documents`, receive a `documentId`, and delete both the stored file and all `pgVector` chunks by `documentId`, authenticated with revocable SHA-256 API keys created in `/admin/api-keys`
- **Enterprise authentication (Local + Active Directory / LDAPS + OTP Webhook)** — supports multi-controller AD failover, custom PKCS12 truststore pinning, per-user login restrictions (`Any` / `Local-only` / `AD-only`), brute-force account lockout, optional webhook-delivered OTP (two-step after password or admin-enabled mobile-only sign-in), and department-scoped `ROLE_DEPT_ADMIN` management
- **Isolated Public Unauthenticated Chatbots (Opt-In, Fail-Closed)** — disabled by default at deployment level (`PUBLIC_CHAT_ENABLED=false`); when explicitly enabled, selected chatbots can be published at `/public/chat/{slug}` with strict `SCOPED`-only RAG isolation (never reading global documents), non-resettable session token caps, per-bot and combined daily token budgets, per-IP rate limiting, and dedicated concurrency caps
- **OWASP Security Hardening & 100% Offline Numeric CAPTCHA** — built-in air-gapped 5-digit numeric PNG CAPTCHA (`GET /captcha/image`, `CAPTCHA_ENABLED=true` default, pure JDK geometric strokes with zero OS font or network dependencies) enforced on password login, mobile OTP login, and public self-registration; enforced `Content-Security-Policy` (no inline scripts), `Permissions-Policy`, CSRF enforcement on all browser forms and authenticated `/api/chat/**` routes, `HttpOnly` + `SameSite=Lax` + `SESSION_COOKIE_SECURE` session cookies, SSRF validation on outbound OTP webhooks, and zero error stack-trace disclosure
- **Hierarchical department-scoped access** — departments support multi-level parent/child hierarchies (e.g., `IT › Helpdesk`); members and department admins of a parent unit automatically inherit access to chatbots of all its child sub-departments
- **Multiple LLM backends** — global OpenAI-compatible endpoint, per-chatbot overrides (vLLM, OpenAI), or local Ollama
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
  -p 5433:5432 \
  pgvector/pgvector:0.8.7-pg18-trixie
```

### 2. Configure environment variables

For local development, the `local` profile can read `src/main/resources/application-local.properties` through the IDE or `spring-boot:run`. Git and Docker ignore this file. Maven keeps it in `target/classes` for local runs and excludes it from both the original and executable JARs. Distribute only the rebuilt executable JAR. Supply deployment settings through environment variables or an external Spring configuration file.

```bash
# Required — LLM chat endpoint
export AI_BASE_URL=https://your-llm-endpoint/v1       # must end with /v1
export AI_API_KEY=your-api-key                         # or: apikey your-key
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

#### Streaming recovery

A chat turn reuses one capacity reservation, prompt and retrieval result. Before the first nonblank text, the SSE endpoint can retry an empty stream or a temporary transport failure twice, waiting 500 ms and then 1 s. The browser receives a transient `retry` event. Partial responses are saved once and never replayed. Explicit output limits, content filters, tool requests and HTTP client errors do not trigger this retry policy. The overall SSE deadline still applies. Provider-side retries and token billing are independent.

Diagnostics include the reported finish reason, elapsed time, time to first nonblank text, chunk count and completion tokens when provided by the model. The `error` event carries a stable `code` and a user-facing message.

#### Interactive replies offline

Flyway V3 enables charts, tables and diagrams for existing and new assistants. Edit the three switches independently in the chatbot form. They govern new replies. Older messages keep their original representation. No npm installation, CDN, hosted font, additional GPU or tool-calling support is required at runtime or during Maven packaging.

The assistant receives format guidance on visual requests. A plain text model can mix normal Markdown with any of the following standalone fences. The server validates completed blocks before publishing them. Malformed, incomplete or disabled blocks remain code. The underlying data still comes from the model or the supplied documents. The renderer does not verify its factual accuracy.

```chart
{"title":"Requests","chartType":"bar","categories":["Jan","Feb","Mar"],"series":[{"name":"Requests","data":[12,15,20]}]}
```

```table
{"title":"Requests","columns":["Month","Count"],"rows":[["Jan",12],["Feb",15],["Mar",20]]}
```

```mermaid
flowchart TD
    A[Submit] --> B[Review]
    B --> C[Notify]
```

- Supported chart types are `bar`, `line`, `pie` (one nonnegative series), `radar` (3–24 axes) and `mixed` (set each series' `type` to `line` or `bar`). Use up to 200 category labels and eight series. Tables accept up to 500 rows and 20 columns.
- Limit each reply to eight widgets. Each payload can contain up to 65,536 UTF-16 units. Mermaid allows 8,000 units and 120 lines with restricted syntax, strict mode and a sandboxed frame. No external resources or user callbacks are needed.
- REST returns `blocks` alongside the original `answer`. SSE preserves raw `token` events and sends `blocks` increments followed by a complete snapshot when widgets exist. Each range is half-open and uses UTF-16 offsets after removing carriage returns. PostgreSQL stores the ordered array in `chat_messages.rich_blocks` (JSONB). Plain replies leave the column null.
- Vendored npm distributions live under `static/js/vendor` with their licenses. Apache ECharts 6.1.0, Tabulator 6.7.1 and Mermaid 11.17.2 load locally on demand. The stylesheet and Persian font are served locally. The browser only constructs chart options from validated data.

#### Content security policy

Every response carries an enforced `Content-Security-Policy` header. Scripts, images, fonts and requests are limited to this application, so injected markup cannot run code or send data to another host. No configuration is needed. When extending the UI, put scripts in `static/js/pages/` and use `data-click` instead of `onclick`, because the browser blocks inline code. `CLAUDE.md` describes the rules.

Behind an HTTPS reverse proxy, forward `X-Forwarded-Proto` and `X-Forwarded-Host`, and do not let the proxy add a second policy. Without the forwarded headers the application redirects to `http://`, and the browser may block sign-in.

#### Database migrations

On startup Flyway applies migrations from the single unified location `classpath:db/migration` (`V1__relational_schema.sql` as the baseline and `V2__PlatformSchema.java` for all subsequent relational and PostgreSQL/pgVector objects). Hibernate then validates the entity mappings. Use a new versioned migration (`V3+`) for future schema changes. H2 tests run the same unified location and skip PostgreSQL-only vector DDL automatically.

- **New database:** Use the PostgreSQL image with pgvector installed. The migration account needs permission to create tables and indexes. A database administrator can preinstall the `vector` extension if the application account cannot install it.
- **Existing Hibernate-managed database:** Back up the database and compare its relational tables, constraints and identity columns with `db/migration/V1__relational_schema.sql`. Resolve differences first. For a database that matches V1, set `SPRING_FLYWAY_BASELINE_ON_MIGRATE=true` for the first startup only. This records V1 as the baseline. V2 adopts any existing `vector_store` table and index, checks the embedding width, preserves its rows, and adds all post-V1 platform tables and columns. Remove the override after this startup. An empty database should use the defaults.
- **Embedding width:** Set `PGVECTOR_DIMENSIONS` before the first migration. Changing the width of an existing store requires a separate migration and re-embedding its documents.

### 4. Log in

Open `http://localhost:8081/login`

Default credentials (change immediately in production):
- **Username:** `admin`
- **Password:** `admin123`

## Environment Variables

For a production server start with the [deployment guide](deploy/README.md). It lists the required settings and the commands that create random keys on Linux and Windows.

| Variable                | Default                                          | Description |
|-------------------------|--------------------------------------------------|-------------|
| `DB_URL`                | `jdbc:postgresql://localhost:5433/chatbot_db`    | PostgreSQL JDBC URL |
| `DB_USERNAME`           | `postgres`                                       | Database username |
| `DB_PASSWORD`           | `postgres`                                       | Database password |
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
| `AI_BASE_URL`           | `http://localhost:8001`                          | **Global chat API base URL. Must end with `/v1`.** The SDK appends `/chat/completions` automatically. Example: `http://localhost:8001/v1` |
| `AI_API_KEY`            | `changeme`                                       | Global chat API key. For custom authorization, prefix with `apikey `: `apikey 283de96a-...`. For standard OpenAI-compatible APIs use the bare key or `Bearer <key>`. |
| `AI_CHAT_MODEL`         | `DeepSeek-R1-qwen-7b-awq`                       | Chat model name as returned by the provider |
| `AI_MAX_TOKENS`         | `3000`                                           | Maximum tokens the model can generate per response |
| `AI_TEMPERATURE`        | `0.2`                                            | Sampling temperature (0 = deterministic, 1 = more creative) |
| `AI_CONTEXT_TOKENS` | `64000` | Context window of the OpenAI-compatible chat models in tokens. Set it to the real limit of the model, for example `max_model_len` in vLLM. Documents, files and history are budgeted against it, and a value above the real limit causes errors on long prompts. A chatbot can have its own value |
| `AI_EMBEDDING_PROVIDER` | `OPENAI_COMPATIBLE`                              | Embedding backend: `OPENAI_COMPATIBLE` or `OLLAMA` |
| `AI_EMBEDDING_BASE_URL` | *(falls back to `AI_BASE_URL` or `OLLAMA_BASE_URL`)* | Embedding API base URL. For OpenAI-compatible **must end with `/v1`**. For Ollama falls back to `OLLAMA_BASE_URL`. |
| `AI_EMBEDDING_API_KEY`  | *(falls back to `AI_API_KEY`)*                   | Embedding API key (OpenAI-compatible only). Same `apikey`/`Bearer` prefix rules. |
| `AI_EMBEDDING_MODEL`    | `text-embedding-ada-002`                         | Embedding model name. For Ollama use e.g. `nomic-embed-text`. |
| `AI_EMBEDDING_SEND_DIMENSIONS` | `false` | Enable only for OpenAI-compatible endpoints that accept an explicit `dimensions` field. Set to `true` if an existing deployment depends on requesting a reduced output width. |
| `PGVECTOR_DIMENSIONS`   | `1024`                                           | **Must match the output dimension of your embedding model.** At most `2000`, the limit of the pgvector HNSW index. Common values: 768, 1024, 1536. To change it later, see [Changing the embedding model](#changing-the-embedding-model). |
| `OLLAMA_BASE_URL`       | `http://localhost:11434`                         | Base URL for the global Ollama instance (used when chatbot provider is OLLAMA and no per-bot URL is set) |
| `OLLAMA_MODEL`          | `llama3`                                         | Default Ollama model name |
| `OLLAMA_CONTEXT_TOKENS` | `16384` | Context window sent to Ollama as `num_ctx`. Evidence, attachments and history are budgeted against it. `0` keeps the Ollama server setting. A chatbot can have its own value |
| `LLM_QWEN_THINKING_MODE` | `CHAT_TEMPLATE` | For switchable Qwen3 and Qwen3.5 models on OpenAI-compatible endpoints, send `chat_template_kwargs.enable_thinking` per request. Use `TOP_LEVEL` for gateways expecting `enable_thinking` directly, or `DISABLED` to omit both fields. |
| `LLM_MAX_CONCURRENT_REQUESTS` | `16` | Per-instance limit shared by REST and SSE chat turns, including retrieval. Excess requests and overlapping turns on the same conversation receive HTTP 429 with Retry-After. Size this for the local model server. |
| `CHAT_HISTORY_LIMIT`    | `20`                                             | Maximum number of prior messages included in each LLM request |
| `CHAT_ARCHIVE_RETENTION_DAYS` | `30` | Retention policy (days) for user-deleted conversations kept in the `ROLE_ADMIN`-only archive: `0` = delete immediately, `-1` = retain indefinitely, `1..3650` = keep up to N days and purge nightly. `/admin/settings` overrides this default |
| `CHAT_ARCHIVE_PURGE_CRON` | `0 0 3 * * *` | Cron schedule for the nightly archived-conversation purge job (in `APP_TIME_ZONE`) |
| `APP_STORAGE_TYPE` | `filesystem` | `filesystem` keeps files under `./data`. `s3` uses an S3-compatible bucket. Copy existing files to the bucket before switching |
| `APP_STORAGE_S3_ENDPOINT` | *(empty)* | Internal endpoint, such as `https://minio.example.local:9000` |
| `APP_STORAGE_S3_BUCKET` | *(empty)* | Existing bucket. The application does not create it |
| `APP_STORAGE_S3_ACCESS_KEY`, `APP_STORAGE_S3_SECRET_KEY` | *(empty)* | Bucket credentials with read, write, list and delete access |
| `APP_STORAGE_S3_REGION` | `us-east-1` | Region expected by the store |
| `APP_STORAGE_S3_PREFIX` | `chatbot/` | Folder of this installation inside the bucket |
| `APP_STORAGE_S3_PATH_STYLE` | `true` | Keep `true` for MinIO, SeaweedFS and most internal stores |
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
| `RAG_SIMILARITY_THRESHOLD` | `0.60` | Minimum cosine similarity for semantic results only. Calibrate on representative questions and documents for each embedding model. |
| `RAG_TOP_K`             | `5`                                              | Maximum number of authorized passages after merging retrieval results |
| `RAG_CHUNKING`          | `STRUCTURED`                                     | Prose chunking strategy: `STRUCTURED` (clause and IMS heading aware) or `FIXED` |
| `RAG_CHUNK_SIZE`        | `1800`                                           | Target characters per extracted RAG text chunk |
| `RAG_CHUNK_MAX_SIZE`    | `2600`                                           | Maximum characters kept intact in a single structural clause/section |
| `RAG_CHUNK_OVERLAP`     | `200`                                            | Character overlap carried when splitting oversized sections |
| `RAG_NEIGHBOR_WINDOW`   | `1`                                              | Adjacent chunks (`chunk_index +/- N`) expanded within the same `section_path` (`0` disables) |
| `RAG_AUTO_SUPERSEDE` | `true` | Mark older revisions of an IMS document as superseded automatically |
| `RAG_WHOLE_DOCUMENT_MAX_CALLS` | `8` | Most model calls for reading one long document. `0` turns whole-document answers off |
| `RAG_WHOLE_DOCUMENT_SECONDS` | `180` | No further part of a long document is started after this time |
| `APP_DATA_DIR`          | `./data`                                         | Local git-ignored disk directory storing uploaded RAG documents |
| `UPLOAD_MAX_FILE_SIZE`  | `50MB`                                           | Maximum size per uploaded document |
| `TIKA_ENABLED`          | `true`                                           | Enable Apache Tika 4.1 extraction for PDFs, Office documents, and images |
| `TIKA_TEXT_URL`         | `http://127.0.0.1:9998`                          | Fast non-OCR Tika container URL (`tika-text`) |
| `TIKA_OCR_URL`          | `http://127.0.0.1:9999`                          | Persian/English Tesseract OCR Tika container URL (`tika-ocr`) |
| `TIKA_OCR_ENABLED`      | `true`                                           | Enable OCR lane for private PNG/JPEG scans and scanned/corrupted-encoding PDFs. When false, a private image fails instead of staying queued |
| `CHAT_IMAGE_MAX_EDGE`   | `8000`                                           | Longest accepted private-image edge, measured from the header before decode |
| `CHAT_IMAGE_MAX_PIXELS` | `16000000`                                       | Maximum private-image width times height before decode |
| `CHAT_IMAGE_VISION_MAX_EDGE` | `1024`                                      | Longest edge of the PNG copy sent to a declared vision model |
| `CHAT_IMAGE_VISION_MAX_COUNT` | `4`                                        | Private images attached to one chat turn |
| `CHAT_IMAGE_VISION_MODELS` | *(empty)*                                     | Comma-separated model names that may receive image bytes. Empty means OCR text only |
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
| `SESSION_COOKIE_SECURE` | `false`                                          | Set to `true` when served over HTTPS (marks the `JSESSIONID` cookie as `Secure` in addition to `HttpOnly` and `SameSite=Lax`) |
| `APP_OTP_ENCRYPTION_KEY`| *(empty — derives fallback key)*                 | Base64-encoded 32-byte AES-256-GCM key used to encrypt the OTP webhook secret at rest (strongly recommended in production) |
| `APP_MODEL_KEY_ENCRYPTION_KEY` | *(built-in value, not secret)* | Encrypts the model keys of chatbots in the database. Set your own value in production and back it up separately |
| `PUBLIC_CHAT_ENABLED`   | `false`                                          | Deployment-level fail-closed kill switch for unauthenticated public chatbots (`/public/chat/{slug}`). When `false`, public routes return 404 and cannot be enabled from the Admin Panel |
| `QUOTA_GLOBAL_DAILY_TOKENS` | `0`                                          | Fallback global daily token quota (`0` = unlimited) when not overridden in `/admin/settings` |
| `QUOTA_GLOBAL_MONTHLY_TOKENS` | `0`                                        | Fallback global monthly token quota (`0` = unlimited) when not overridden in `/admin/settings` |
| `RAG_CATALOG_LOCAL_MODEL` | *(empty)*                                      | Optional local loopback Ollama model for opt-in manual catalog subject enrichment |

### URL format — important

Path suffixes are appended automatically — never include them in the env vars:

| Variable | SDK appends | Correct value example |
|---|---|---|
| `AI_BASE_URL` | `/chat/completions` | `http://localhost:8001/v1` |
| `AI_EMBEDDING_BASE_URL` (OpenAI-compatible) | `/embeddings` | `http://localhost:8001/v1` |
| `AI_EMBEDDING_BASE_URL` (Ollama) | `/api/embed` | `http://localhost:11434` |
| `OLLAMA_BASE_URL` | `/api/embed` | `http://localhost:11434` |

**OpenAI-compatible URLs must end with `/v1`.** Ollama URLs must be host + port only — no path.

Common mistakes:
```bash
# Wrong — includes the path
AI_EMBEDDING_BASE_URL=http://localhost:11434/api/embeddings   # → 404

# Wrong — missing /v1
AI_BASE_URL=http://localhost:8001                      # → 404

# Correct
AI_EMBEDDING_BASE_URL=http://localhost:11434
AI_BASE_URL=http://localhost:8001/v1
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
2. **Persistent document queue and recovery**
   - Flyway V10 creates work records for interrupted native imports. Each instance uses its existing Tika worker, picks the highest priority ready job and breaks ties by due time and document ID. A 120-second database lease renews every 30 seconds. Recovery checks run every five seconds.
   - Native uploads with identical SHA-256 and the same global scope or exact bot set are skipped. A scope edit updates the searchable metadata in the same transaction. An explicit reindex keeps the current index live until publication succeeds.
   - Pause takes effect after a blocking step finishes. Resume repeats integrity checks, scanning when enabled, and extraction. It reuses matching batches of 32 embeddings from private staging. Increment `RAG_EMBEDDING_REVISION` when replacing model weights under the same name. Successful publication removes checkpoints. Failed or paused jobs keep them until completion, explicit replacement or document deletion.
   - Progress is an estimate based on phases and completed batches. Tika and storage outages retry with backoff capped at 300 seconds. Other transient errors use `RAG_JOB_MAX_ATTEMPTS` (default 4). Refused or empty files stop for review. Catalog-only refreshes use existing passages at low priority without re-embedding.
3. **Smart Two-Lane Extraction & Persian PDF Quality Repair:**
   - **Direct UTF-8 Fast Path:** Plain-text files (`.txt`, `.md`, `.csv`, `.tsv`, `.json`, `.log`, `.yml`) are read directly from disk without requiring Tika.
   - **Text Lane (`tika-text:9998`):** Word, Excel, PowerPoint, OpenDocument, RTF, and digital-text PDFs. Visual-order **reversed Persian PDF text layers** are detected via lexical scoring and repaired in memory without OCR overhead.
   - **OCR Lane (`tika-ocr:9999`):** Images (`.png`, `.jpg`, `.tiff`, `.webp`) and scanned or corrupted-font (`GARBAGE`) PDFs are automatically routed to Tesseract OCR (`fas+eng`).
4. **Per-Document Chatbot Assignment:**
   - Each uploaded file can be marked **Global / Shared** (searchable by all RAG-enabled chatbots) or restricted to **one or multiple specific chatbots**. Re-assigning chatbots on an existing file updates its vector scope cleanly.

### Optional offline antivirus for native knowledge documents

`app.jobs.clamd-enabled=${RAG_CLAMD_ENABLED:false}` defaults to disabled. The application opens no scanner connection while disabled, even with a configured host. SHA-256 and length checks remain enabled. This setting covers native knowledge indexing, including reindexing. It does not scan private chat attachments or the external vector API.

To opt in with an existing internal clamd, set `RAG_CLAMD_ENABLED=true`, `RAG_CLAMD_HOST` and `RAG_CLAMD_PORT` (default 3310). Restrict the scanner to a private network. Each file must receive an explicit clean response before extraction. A rejection stops the attempt. A timeout or invalid reply prevents publication and follows the retry budget. Align scanner limits with upload limits.

To use the optional Compose overlay, preload the approved local ClamAV image on the Docker host. Set `CLAMAV_IMAGE` to the imported tag or digest. Supply current trusted signature databases under `deploy/docker/app/data/clamav/` readable by the container user. From `deploy/docker/app` run `docker compose -f docker-compose.yml -f compose.clamav.yml up -d --pull never` after enabling the flag. The overlay supplies the scanner hostname, mounts signatures read-only, starts clamd directly, publishes no scanner port and disables image pulls for the scanner. No image, definitions or internet updater are bundled. Update signatures through the organization's offline transfer process and verify scanner readiness after restart.

## Access to chatbots, managers and self-registration

A person can use a chatbot through a department or as a member.

| Setting on `/admin/chatbots` | Effect |
|---|---|
| Department | Users of this department and of its parents can use the chatbot. Department managers administer it |
| Further departments | Their users can use the chatbot too. Their managers do not administer it |
| Managers | Several persons, entered by username or mobile number |
| Requests for access | People may ask for this chatbot, if `REGISTRATION_ENABLED=true` |

**A chatbot manager** decides requests, adds and removes members on `/admin/access`, and manages the documents of that chatbot only. Model settings, conversations, users and other chatbots stay closed. Any account can be a manager.

**Self-registration:** a visitor opens `/register`, chooses a chatbot and enters a name and mobile number. After approval the person signs in with a one-time code. A signed-in user asks at `/account/access`. The setup is in the [deployment guide](deploy/README.md#6-self-registration).

**Limited documents:** a member gets answers from all documents of the chatbot or only from chosen categories and single documents. Both can be combined.

- Categories are defined at `/admin/documents/categories`. A document can have several, set at upload, in the document dialog or for many selected documents.
- The limit applies to the user in that chatbot, even if a department also gives access. It covers keyword, vector, number, list, count and complete-document answers, and it applies from the next question.
- A single document is chosen by file name in the access dialog. A later revision is another document and must be chosen as well, so a category suits documents that are revised. After the last chosen document is deleted, the member gets no document.
- A document without a category is not used for a limited member unless it was chosen individually. This includes documents that are open to every chatbot, and passages that belong to no file.
- Full administrators and managers of the chatbot are not limited.
- The dialog finds accounts by name, username or mobile number. A chatbot manager finds only persons of the own departments and of the departments of the chatbot, without mobile numbers, and enters other persons by the exact username or number.
- Database reports follow their own chatbot and department rules, not the document categories.
- Text from an earlier answer in the same conversation stays visible after access was reduced.

## Hierarchical Organizational Departments

Organizational departments (`/admin/departments`) support **multi-level parent/child hierarchies** (`parent_id`):

- **Example structure:** `Information Technology (IT)` → `Helpdesk`, `Network & Infrastructure`, `Cybersecurity`.
- **Downward Access Inheritance:**
  - Users assigned to a **parent department** (e.g., `IT`) automatically inherit access to chatbots of `IT` **and all of its child/descendant sub-departments** (`IT › Helpdesk`, `IT › Network & Infrastructure`, etc.).
  - Department Administrators (`ROLE_DEPT_ADMIN`) assigned to `IT` likewise inherit management permissions over chatbots and RAG documents across `IT` and all its sub-departments.
  - Conversely, users assigned only to a child department (`Helpdesk`) can only access `Helpdesk` (and any sub-units beneath `Helpdesk`), never parent-only or sibling departments.
- **Cycle & Deletion Guards:** Circular parent assignments are blocked automatically, and parent departments with active sub-departments cannot be deleted until their sub-departments are reassigned or removed.

## Access Model, Cloneable Role Groups & 3-Tier Token Quotas

Access control combines **hierarchical department scoping** with **fine-grained permission groups** (`/admin/roles`) and **3-tier token consumption quotas**:

### 1. Three Built-in Default Groups (`FixedRole`)

On startup, three protected system groups are automatically seeded and synchronized:

| System Group | Display Label | Default Capabilities |
|---|---|---|
| `ROLE_ADMIN` | System Administrator | Unrestricted access across all departments, chatbots, RAG documents, users, groups, API keys, global settings, and chat monitoring/audit. |
| `ROLE_DEPT_ADMIN` | Department Manager | Scoped strictly to their assigned department hierarchy. Chat tools: `CHAT_FEEDBACK`, `CHAT_VIEW_CITATIONS`, `CHAT_THINKING_TOGGLE`, `CHAT_ADVANCED_TOOLS`, `CHAT_COPY_REPLY`, `CHAT_COPY_CODE`, `CHAT_DOWNLOAD_VISUAL`, `CHAT_ATTACH_FILE`, `CHAT_DOWNLOAD_ATTACHMENT`, `TICKET_USE`. Image tools: `CHAT_ATTACH_IMAGE`, `CHAT_VIEW_IMAGE_THUMBNAIL`, `CHAT_DOWNLOAD_IMAGE`, `CHAT_VIEW_OCR_TEXT`, `CHAT_USE_IMAGE_OCR`, `CHAT_USE_IMAGE_VISION`. Department tools: `DEPT_MANAGE_CHATBOTS`, `DEPT_MANAGE_DOCUMENTS`, `DEPT_MANAGE_ACCESS` (approve requests, enable/disable user chatbot access, set document limits), and `DEPT_MANAGE_TICKETS`. Creating, editing and deleting a chatbot stay with `ROLE_ADMIN`. No `ADMIN_MANAGE_ATTACHMENTS`. |
| `ROLE_USER` | Regular User | **Chat, reply feedback, and support tickets (`CHAT_USE`, `CHAT_FEEDBACK`, `TICKET_USE`)** — chat with authorized chatbots, rate replies, and open support tickets without citation pills, Deep Reasoning toggle, file/image upload, or admin menus. |

**Reply feedback:** To stop a group from rating replies, clone `ROLE_USER`, clear `CHAT_FEEDBACK` in the copy and assign only the copy to those users. Permissions of several groups add up, so a user who also keeps `ROLE_USER` can still rate. `ADMIN_REVIEW_FEEDBACK` opens the review page and can be given to a custom group. Deleting a conversation deletes its feedback.

### 2. Cloning Built-in Groups & Creating Custom Groups (`/admin/roles`)

- **Clone & Customize:** Any of the 3 default groups (or any existing custom group) can be **cloned in one click** at **`/admin/roles`** into a new group (e.g., `ROLE_SENIOR_ANALYST` cloned from `ROLE_USER` with `CHAT_VIEW_CITATIONS` and `CHAT_THINKING_TOGGLE` enabled, without granting admin panel access).
- **Hidden sources:** Without `CHAT_VIEW_CITATIONS`, a user sees neither the document nor the report behind an answer. File names, locations and report names are also removed from the prompt, so the model cannot repeat them. An automatic document title is the file name, so a document list shows this user only the number and subject, or "unnumbered document". The title appears in the list after an administrator verified the catalog entry. Text inside the document itself is not changed. To allow it, clone `ROLE_USER` and add this permission. Audit pages always show the sources.
- **Create from Scratch:** Administrators create a custom group from any subset of `Permission`. The matrix on `/admin/roles` is the current list: chat (`CHAT_USE`, `CHAT_FEEDBACK`, `CHAT_VIEW_CITATIONS`, `CHAT_THINKING_TOGGLE`, `CHAT_ADVANCED_TOOLS`, `CHAT_COPY_REPLY`, `CHAT_COPY_CODE`, `CHAT_DOWNLOAD_VISUAL`, `CHAT_ATTACH_FILE`, `CHAT_DOWNLOAD_ATTACHMENT`), images (`CHAT_ATTACH_IMAGE`, `CHAT_VIEW_IMAGE_THUMBNAIL`, `CHAT_DOWNLOAD_IMAGE`, `CHAT_VIEW_OCR_TEXT`, `CHAT_USE_IMAGE_OCR`, `CHAT_USE_IMAGE_VISION`), department (`DEPT_MANAGE_CHATBOTS`, `DEPT_MANAGE_DOCUMENTS`) and administration (`ADMIN_ALL_DEPARTMENTS`, `ADMIN_MANAGE_USERS`, `ADMIN_MANAGE_DEPARTMENTS`, `ADMIN_MANAGE_API_KEYS`, `ADMIN_MANAGE_SETTINGS`, `ADMIN_AUDIT_CHATS`, `ADMIN_MANAGE_ATTACHMENTS`). File formats and image formats are chosen separately. An empty format list means every kind allowed by the checked upload permission.
- **Per-Chatbot Delegated Group Ownership (`/admin/roles`):** Without granting full admin or department-wide roles, administrators can bind any group to **specific individual chatbots** (for example, granting a "Tender Managers" group ownership of the "Tender Chatbot") with three independent capabilities per chatbot:
  1. **Manage Chatbot RAG Files:** Upload, assign/detach, re-index, and delete RAG documents scoped to that chatbot at `/admin/documents` (shared documents also attached to other chatbots cannot be deleted by a single-bot manager).
  2. **Edit Operational Chatbot Settings:** Update the chatbot's `systemPrompt`, `description`, `icon`, and feature switches (`ragEnabled`, `thinkingEnabled`, charts/tables/diagrams, active toggle) at `/admin/chatbots`, while chatbot creation, deletion, department ownership, `ragFilterKey`, and LLM endpoint/provider/key remain locked.
  3. **Audit Chatbot Conversations:** View user conversations and transcripts exclusively for that chatbot at `/admin/chats`.
- **Searchable admin lists:** Every list has a server-side search box and pages of 25 rows. The document list can also be filtered by chatbot, including shared documents, and by state. Arabic and Persian letters and digits match each other.
- **Chat Monitoring, Audit & Deleted Archive (`/admin/chats`):** Administrators (and any custom group granted global `ADMIN_AUDIT_CHATS` or per-chatbot audit access) can review and inspect active user conversation transcripts and per-message token metrics at **`/admin/chats`**. When a user deletes a conversation, it disappears immediately from their workspace and (unless archive retention is set to `0`) moves into a dedicated **Deleted Archive** (`/admin/chats?view=archived`) visible strictly to **`ROLE_ADMIN`**. Retention is configured in **`/admin/settings`** (`0` = immediate permanent deletion, `-1` = keep indefinitely, `1..3650` = retain up to N days with automatic nightly purge including private attachments).

### 3. Hierarchical 3-Tier Token Quotas (`User → Group → Global`)

Both **daily** (rolling today from `00:00`) and **monthly** (from the 1st of the calendar month) token limits (`inputTokens + outputTokens`) are enforced before starting any chat request (`HTTP 429` when exceeded):

1. **Tier 1 — User Override (`/admin/users`):** If a user has an explicit daily or monthly token limit set (`> 0`), that limit applies. Setting **`-1`** explicitly exempts the user (`Unlimited`) regardless of group or global limits.
2. **Tier 2 — Group / Role Limit (`/admin/roles`):** If the user's own field is blank (`null` = inherit), the system inspects all groups assigned to the user. If any assigned group is set to `-1`, the user is unlimited; otherwise, if one or more groups define a positive limit, the **highest (most permissive)** group limit applies.
3. **Tier 3 — Global Application Setting (`/admin/settings`):** If neither the user nor any of their groups defines an explicit limit, the runtime **Global Default Daily / Monthly Token Limit** configured in **`/admin/settings`** applies (`0` or blank = unlimited globally).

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

### Document types

An administrator manages the document types at `/admin/documents/types` and selects one or more of them in the catalog entry of a document. Added types also work in questions such as "list the minutes" when the question contains the type name. The automatic extraction assigns the original types only. A type in use cannot be deleted, and the general type cannot be changed.

### Revisions of IMS documents

Each document is valid, superseded or a draft. Only valid documents answer ordinary questions.

- **Automatic:** When `IMS-PR-005` revision 3 is indexed, revision 2 becomes superseded. If revision 3 is deleted, disabled or marked as a draft, revision 2 becomes valid again. The rule applies to procedures, work instructions, forms and manuals with a document code and a revision, for example `IMS-PR-005-R3.docx` or `HSE-WI-12 Rev 4.pdf` (including localized revision keywords and digits).
- **Scope:** The new revision must be assigned to every chatbot that has the old one. Otherwise the old one stays valid, so no chatbot loses the document. Attachments and tender files are never superseded.
- **Manual:** Select documents on `/admin/documents`, choose a state and save it. A manual choice is kept until "automatic" is selected.
- **Earlier revisions:** A question about "the previous revision", "revision 2" or the difference between revisions also uses superseded documents. The answer says that the revision is no longer valid. Drafts never answer.

**After an upgrade:** Run the catalog rebuild on `/admin/documents` once. Codes and types of existing IMS documents are read again, and older revisions are then marked. Set `RAG_AUTO_SUPERSEDE=false` to decide every state by hand.

### Summaries and checklists of a complete document

Ordinary retrieval reads a few passages. When a question asks for a summary, a checklist or all requirements, and it concerns one document, the complete document is read. A document that fits the model window is sent at once. A longer one is read in parts, which needs one model call for each part and shows the progress in the chat.

When the limit of calls or time is reached, the answer ends with a notice that names the unread pages. The tokens of all parts count towards the quota. Public chatbots and spreadsheets are excluded.

### Answers only from documents

The chatbot form has the switch "only from documents". Such a chatbot never answers from the general knowledge of the model. When no document, report or attached file supports an answer, the application sends a fixed message without calling the model. The message can be changed for each chatbot. Greetings and questions about its abilities receive a short reply.

The switch cannot guarantee a correct answer: when related passages are found, the model still writes the text. Check important amounts and dates in the source.

### Deleting records

Users, chatbots, departments, custom groups and document types are deleted only when nothing refers to them. Otherwise the page names the related data, such as conversations or documents, and nothing is deleted. Disable a user or chatbot that is no longer needed.

### Document catalog and scoped retrieval

Flyway V8 adds a catalog row per indexed knowledge document. V9 indexes the PostgreSQL vector metadata document ID. On startup, missing and stale rows are rebuilt from up to eight existing chunks per file. This does not reprocess files or regenerate embeddings. Documents without readable chunks require a successful indexing run. Native and external ingestion also populate the catalog.

The catalog uses global scope and current explicit chatbot assignments. Legacy tag-only vectors remain searchable through ordinary hybrid search but cannot contribute to inventory counts. Unnumbered files remain separate. Matching numbers are grouped within a document type after access filtering. A verified subject takes priority over automatically extracted subjects. Extraction scores indicate the rule used and are not probabilities.

| Request | Behavior |
|---|---|
| Inventory or count | Read all matching logical groups independently of the chunk budget. Include the physical file count. |
| Subject by number | Normalize Persian, Arabic and Latin digits, leading zeros and tender prefixes. Preserve source numbering for display. |
| Comparison | Compare registered topics directly. Divide the passage budget across requested groups for detailed comparisons. |
| Detail by number | Restrict keyword and semantic candidates to authorized file IDs. Rerank locally using term coverage and reciprocal rank. |
| Other requests | Keep existing directory and hybrid retrieval paths. |

Direct answers bypass chat inference unless the current turn includes attachment context. The catalog does not implement arbitrary aggregations or field filters. Review automatic subjects before relying on them for reporting, especially for scanned covers or mixed-direction text.

System administrators can review the metadata in the document manager, correct grouping numbers, and save verified fields. A manual rebuild skips verified rows. The admin citation panel shows the route, source methods, file and passage counts and generation mode. Ordinary citation permissions never expose this trace.

Optional local extraction is disabled by default. Set `RAG_CATALOG_LOCAL_MODEL` to an already installed offline Ollama model on loopback port 11434 to fill missing subjects for recognized types during manual rebuilds only. Use a local model with cloud features disabled. Only verbatim single-line quotes from the supplied cover are accepted. Each request has a 20-second timeout. Manual refreshes run as low-priority jobs. Review queue status in the document manager.

### External pgVector & File Ingestion REST API (`/api/v1/external`)

This API is off by default. Set `EXTERNAL_RAG_API_ENABLED=true` to use it.

External applications (for example, an external OCR + chunking + embedding microservice, ETL worker, or document management platform) can push **both physical files AND pre-computed vector embeddings** directly into this application's `pgVector` store (`vector_store`) and local `data/` storage over HTTP, receive a persistent **`documentId`**, and later delete both the stored file and all of its `pgVector` rows using that **`documentId`**.

#### Step 1 — Create an API Key in the Admin Panel (`/admin/api-keys`)

1. Sign in as an administrator (`ROLE_ADMIN` or `ADMIN_MANAGE_API_KEYS`) and open **`http://localhost:8081/admin/api-keys`**.
2. Enter a descriptive name (e.g., `External OCR Pipeline`) and optional expiration days, then click **Create Key**.
3. Copy the generated raw token immediately — it has the format **`pck_<24-hex-keyId>_<secret>`** and is **displayed only once** (only its SHA-256 hash is stored in PostgreSQL).
4. Pass the API key on every request to `/api/v1/external/**` using **any** of these headers:
   - `Authorization: Bearer pck_...`
   - `Authorization: apikey pck_...`
   - `X-API-Key: pck_...`

#### Step 2 — Verify Connectivity & Expected `PGVECTOR_DIMENSIONS`

```bash
curl -s http://localhost:8081/api/v1/external/health \
  -H "Authorization: Bearer pck_0123456789abcdef01234567_yourSecretToken"
```

Response (`200 OK`):
```json
{
  "success": true,
  "service": "private-chatbot-external-rag-api",
  "pgvectorDimensions": 1024,
  "principal": "api-key:External OCR Pipeline"
}
```

> **Dimension Validation:** Every pre-computed `embedding` array you submit **must** have the exact length reported by `pgvectorDimensions` (configured via `PGVECTOR_DIMENSIONS`, default `1024`). Pre-embedded chunks are batch-inserted directly into PostgreSQL `vector_store` via JDBC without re-running any local embedding model.

#### Step 3 — Upload a Physical File Together with Pre-Embedded Chunks (`multipart/form-data`)

Send the binary file in the **`file`** form part (stored on disk under `./data/documents/<uuid>/<filename>`) and the pre-computed chunks/embeddings + chatbot scoping metadata in the **`payload`** JSON form part:

```bash
curl -X POST http://localhost:8081/api/v1/external/documents \
  -H "Authorization: Bearer pck_0123456789abcdef01234567_yourSecretToken" \
  -F "file=@./hr-policy-1405.pdf" \
  -F 'payload={
    "globalScope": false,
    "chatbotIds": [1, 3],
    "chatbotTags": ["hr", "policy"],
    "chunks": [
      {
        "content": "Article 1 requires employees to work 44 hours per week.",
        "page": 1,
        "unitLabel": "Page 1",
        "metadata": { "department": "HR" },
        "embedding": [0.0124, -0.0341, 0.0087]
      },
      {
        "content": "Article 2 grants 26 working days of annual leave.",
        "page": 2,
        "unitLabel": "Page 2",
        "embedding": [-0.0042, 0.0219, 0.0195]
      }
    ]
  }'
```
*(Note: Each `"embedding"` array in production contains `PGVECTOR_DIMENSIONS` floats, e.g., `1024` numbers.)*

Response (`201 Created`):
```json
{
  "success": true,
  "documentId": 104,
  "filename": "hr-policy-1405.pdf",
  "fileStored": true,
  "fileSize": 482910,
  "sha256": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
  "status": "INDEXED",
  "globalScope": false,
  "assignedChatbotIds": [1, 3],
  "chatbotTags": ["hr", "policy"],
  "chunkCount": 2,
  "chunkIds": [
    "3fa85f64-5717-4562-b3fc-2c963f66afa6",
    "8d2e91f0-12a4-4f0b-9e8a-7c1b5d3f9012"
  ],
  "error": null
}
```

Save the returned **`documentId` (`104`)** in your external system so you can inspect or delete the document later.

#### Step 4 — Alternative Ingestion Modes (Pure JSON or Raw File Queueing)

- **Mode B — Pure JSON Pre-Embedded Chunks (`application/json`, with optional `fileBase64`):**
  If your external pipeline only wants to push pre-embedded chunks (or pass the raw file inline as `fileBase64`), send JSON to `POST /api/v1/external/documents` (or `POST /api/v1/external/documents/json`):
  ```bash
  curl -X POST http://localhost:8081/api/v1/external/documents/json \
    -H "X-API-Key: pck_0123456789abcdef01234567_yourSecretToken" \
    -H "Content-Type: application/json" \
    -d '{
      "filename": "ocr-batch-42.pdf",
      "globalScope": true,
      "chunks": [
        {
          "content": "Text extracted by the external OCR service...",
          "page": 1,
          "unitLabel": "Page 1",
          "embedding": [0.0124, -0.0341, 0.0087]
        }
      ]
    }'
  ```
- **Mode C — Chunks Without Embeddings (Server-Side Embedding):**
  If you omit `"embedding"` on chunks, Private Chatbot automatically computes embeddings using its configured `AI_EMBEDDING_MODEL` before storing them in `vector_store`.
- **Mode D — Raw File Only (Local Sequential Apache Tika + Embedding Queue):**
  If you upload only `-F "file=@scan.pdf"` without `chunks`, the file is saved in `./data` and queued (`202 Accepted`, `"status": "QUEUED"`) for Private Chatbot's sequential Apache Tika 4.1 + embedding pipeline.

#### Step 5 — Inspect & Delete a Document and Its `pgVector` Chunks by `documentId`

- **Get status & metadata of a document:**
  ```bash
  curl -s http://localhost:8081/api/v1/external/documents/104 \
    -H "X-API-Key: pck_0123456789abcdef01234567_yourSecretToken"
  ```
- **Delete the physical file (`data/`) AND all its `vector_store` rows by `documentId`:**
  ```bash
  curl -X DELETE http://localhost:8081/api/v1/external/documents/104 \
    -H "X-API-Key: pck_0123456789abcdef01234567_yourSecretToken"
  ```
  Response (`200 OK`):
  ```json
  {
    "success": true,
    "deletedDocumentId": 104,
    "deletedChunks": 2
  }
  ```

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
        "jsCode": "const text = $input.first().json.text;\n\nconst CHUNK_SIZE = 500;   // characters — lower this for more precise matching\nconst OVERLAP = 80;\n\n// ---------- Farsi normalization ----------\nfunction normalizeFarsi(input) {\n  if (!input) return \"\";\n  return input\n    // Arabic letters → Farsi\n    .replace(/\\u0643/g, \"\\u06A9\")\n    .replace(/[\\u064A\\u0649\\u0626]/g, \"\\u06CC\")            // Arabic yeh, alef maksura, yeh with hamza\n    .replace(/\\u0629/g, \"\\u0647\")               // teh marbuta\n    .replace(/[\\u0623\\u0625\\u0622]/g, \"\\u0627\")           // alef variants with hamza\n    .replace(/\\u0624/g, \"\\u0648\")\n    .replace(/\\u0640/g, \"\")           // tatweel (kashida)\n    // remove diacritics / harakat\n    .replace(/[\\u064B-\\u0652\\u0670\\u0653-\\u0655]/g, \"\")\n    // Arabic digits → Farsi (Latin digits left untouched for technical names)\n    .replace(/[\\u0660-\\u0669]/g, d => String.fromCharCode(d.charCodeAt(0) - 0x0660 + 0x06F0))\n    // normalize ZWNJ: trim spaces around it and collapse repeats\n    .replace(/[ \\t]*\\u200C[ \\t]*/g, \"\\u200C\")\n    .replace(/\\u200C{2,}/g, \"\\u200C\")\n    // collapse whitespace (except newlines)\n    .replace(/[^\\S\\n]+/g, \" \")\n    .trim();\n}\n// -----------------------------------------\n\nconst clean = normalizeFarsi(text);\n\n// Sentence boundaries: period, Farsi/Latin question & exclamation, ellipsis, semicolon, newline\nconst sentences = clean\n  .split(/(?<=[.!?\\u061F…\\u061B\\n])\\s*/)\n  .map(s => s.trim())\n  .filter(Boolean);\n\nconst items = [];\nlet chunk = \"\";\n\nconst push = (c) => {\n  const t = c.trim();\n  if (t) items.push(t);\n};\n\nfor (const s of sentences) {\n  // Force-split a sentence longer than the chunk size\n  if (s.length > CHUNK_SIZE) {\n    push(chunk);\n    chunk = \"\";\n    for (let i = 0; i < s.length; i += CHUNK_SIZE - OVERLAP) {\n      push(s.slice(i, i + CHUNK_SIZE));\n    }\n    continue;\n  }\n\n  if ((chunk + \" \" + s).length > CHUNK_SIZE) {\n    push(chunk);\n    chunk = chunk.slice(-OVERLAP) + \" \" + s;  // carry overlap\n  } else {\n    chunk = chunk ? chunk + \" \" + s : s;\n  }\n}\npush(chunk);\n\n// Output with metadata\nreturn items.map((chunk, index) => ({\n  json: { chunk, index, length: chunk.length }\n}));"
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

## Database reports

A chatbot can answer questions such as "how much did we sell in Mehr?" from one external database. An administrator writes the `SELECT`. The model only chooses a report and suggests values for its filters. It never sees or writes SQL.

### Set up the connection

1. Ask the database administrator for an account with `SELECT` on the approved views and nothing else. A replica or staging copy is preferable to the production database.
2. Set `REPORT_DB_ENABLED=true`, the type, the URL and the account, then restart the application.

| Type | URL |
|---|---|
| `postgresql` | `jdbc:postgresql://host:5432/staging` |
| `sqlserver` | `jdbc:sqlserver://host:1433;databaseName=staging;encrypt=true` (add `trustServerCertificate=true` only for a self-signed certificate on a trusted network) |
| `oracle` | `jdbc:oracle:thin:@//host:1521/service` |
| `mysql` | `jdbc:mysql://host:3306/staging` |

A wrong type or an empty URL stops the start. An unreachable server does not: only reports are unavailable, and ordinary chat continues.

The account's rights are the main protection. PostgreSQL, Oracle and MySQL also run each report in a read-only transaction. SQL Server has no such mode, so there the application relies on the `SELECT`-only check, a rollback after each report and the account's rights. Do not give the account more than `SELECT`.

### Define a report

Open `/admin/reports` as `ROLE_ADMIN`:

```sql
SELECT customer AS "Customer", SUM(amount) AS "Amount"
FROM v_sales
WHERE order_date >= :from_date AND order_date < :to_date
  AND (:customer IS NULL OR customer LIKE :customer)
  AND department_code IN (:allowed_departments)
GROUP BY customer
ORDER BY SUM(amount) DESC
```

- Write each variable value as `:name`. The form then asks for its label, type, accepted values and whether it is required. Values are validated and bound as prepared-statement parameters.
- Users may write Shamsi or Gregorian dates. Use the "end of range" type with `<`, so the last day is included. For views that store Shamsi dates as text, use the Shamsi text type (`1405/07/01`).
- The application counts the rows of every report. To add up columns as well, enter their names under "columns to add up". Use only columns whose rows share one unit. The figures cover all rows, including those that are not shown. Above 50,000 rows, or when reading takes longer than the time limit, no count or total is given.
- Calculate averages and totals per group in the query. The model is told not to calculate from the rows.
- For a filter with several values, such as "rejected or cancelled", write `(:status IS NULL OR status IN (:status))` and select "several values". It works for exact text and numbers, with up to 20 values.
- Assign at least one chatbot and one department. A user needs both, and access to a parent department includes its children. An unassigned report is available to nobody.
- The assignment decides who may use a report. Use `:allowed_departments` or `:current_username` in the query to decide which rows each person sees. The application fills these two, and the model cannot see or change them. `:allowed_departments` contains the "report code" set on `/admin/departments`. Without a code the report is refused.
- An administrator can use every assigned report, and `:allowed_departments` then contains the codes of all departments.
- Test the query in the form before saving. The trial runs with the same limits.

### What the user sees

When a required value is missing, the chatbot asks for it. Otherwise the answer has a short text from the model, followed by the rows, the count and totals, the filters and the time. The report name is added only for users with `CHAT_VIEW_CITATIONS`. The application writes this second part, so its figures do not depend on the model. A report shows up to 50 rows, or the number set in its form (at most `REPORT_DB_MAX_ROWS`). A shortened list ends with "…", while the count and totals still cover all rows.

Returned rows are sent to the chat model of that chatbot. Assign reports with sensitive data only to chatbots whose model endpoint is approved for it. Each run is listed on `/admin/reports/runs` with the user, filters, duration and row count, but without the returned rows.

The bundled drivers work offline. Licenses: PostgreSQL (BSD-2-Clause), SQL Server (MIT), Oracle (Oracle Free Use Terms and Conditions) and MySQL (GPLv2 with the Universal FOSS Exception). Check these terms before distributing the application outside your organization.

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
AI_BASE_URL=http://localhost:8001/v1   # must end with /v1
AI_API_KEY=apikey 283de96a-...               # your key (see API key format below)
AI_CHAT_MODEL=DeepSeek-R1-distill-qwen-32b   # exact model name from the provider
AI_MAX_TOKENS=3000                            # max tokens per response (default: 3000)
AI_TEMPERATURE=0.2                            # 0 = deterministic, 1 = creative (default: 0.2)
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
| OpenAI-compatible API | `apikey <key>` | `apikey 283de96a-b069-565e-bcf6-...` |
| Standard OpenAI / OpenAI-compatible | bare key | `sk-proj-...` |
| Explicit Bearer | `Bearer <key>` | `Bearer sk-proj-...` |

A bare key without a prefix is automatically sent as `Bearer <key>`. The same rules apply to the global chat key, the key of a chatbot and the embedding key.

---

### Encryption of model keys

The API keys of chatbots are encrypted in the database with `APP_MODEL_KEY_ENCRYPTION_KEY`. Existing keys are encrypted at the next start. The built-in default is part of the source code and does not protect against anyone who has it. Before the first start in production, set your own value, for example from `openssl rand -base64 32`.

- Keep a copy of this value outside the database backup. A backup that contains both protects nothing.
- When the value is lost or changed, chatbots with their own key stop answering and the log names them. Restore the value, or enter each key again.
- Database backups made before the encryption still contain the readable keys. Replace those keys at the provider if the backups left your control.

### Matching the settings to the model

| Setting | Where | Rule |
|---|---|---|
| Context window | **Context Window** on the chatbot, otherwise `AI_CONTEXT_TOKENS` or, for Ollama, `OLLAMA_CONTEXT_TOKENS` | Use the real limit of the model, at least 8000. For Ollama the value is sent as `num_ctx`, and a larger one needs more GPU memory |
| Output limit | **Max Tokens** on the chatbot. `AI_MAX_TOKENS` applies to `GLOBAL` chatbots only | Sent as `max_completion_tokens`, or `num_predict` for Ollama. Some older servers ignore or refuse `max_completion_tokens`. Leave the field blank for a chatbot with its own endpoint |
| Temperature | **Temperature** on the chatbot. `AI_TEMPERATURE` is always sent for `GLOBAL` chatbots | Some models refuse any temperature. Give such a model its own endpoint and leave the field blank |
| Top-P and penalties | On the chatbot | Sent to all providers. A model or server may ignore them |
| Thinking | On the chatbot and per message | When an Ollama model answers that it does not support thinking, the request is repeated without the option, and the chatbot stops sending it until it is saved again or the application restarts |

Token statistics and quotas are estimates based on the length of the text. They limit usage, but they are not a basis for exact costs.

---

### Connecting to OpenAI-Compatible APIs (vLLM, OpenAI) vs. Ollama — Complete Guide

A very common pitfall when configuring LLM backends is **when to include `/v1` in the Base URL** and **how to translate a working `curl` command into the Admin Panel fields**.

#### 1. Key Differences: `OPENAI_COMPATIBLE` vs. `OLLAMA`

| Setting | `OPENAI_COMPATIBLE` (vLLM, OpenAI, LiteLLM, LM Studio) | `OLLAMA` (Native Ollama Server) |
|---|---|---|
| **Requires `/v1` in Base URL?** | **YES — MUST end with `/v1`** | **NO — host and port only** |
| **Correct Base URL (Host)** | `http://localhost:8000/v1` | `http://localhost:11434` |
| **Correct Base URL (App in Docker)** | `http://host.docker.internal:8000/v1` | `http://host.docker.internal:11434` |
| **Path automatically appended by SDK** | `/chat/completions` (chat) & `/embeddings` (RAG) | `/api/chat` (chat) & `/api/embed` (RAG) |
| **API Key required?** | Yes — enter actual key, `apikey <key>`, or **`EMPTY`** if local vLLM has no auth | No — leave **API Key** blank |
| **Model Name** | Exact `"model"` string expected by `/v1/models` | Exact `NAME` shown by `ollama list` (e.g., `qwen3.5:4b`) |

> **Why does Ollama NOT use `/v1` here?**
> When you choose **`OLLAMA`** as the provider, Spring AI uses Ollama's native API (`/api/chat` and `/api/embed`), which supports native Ollama controls such as `think` toggling and model keep-alive. Enter **`http://localhost:11434`** (host + port only). A trailing `/`, `/v1` or `/api` is removed automatically. To use the OpenAI-compatible API of Ollama instead, select `OPENAI_COMPATIBLE` and keep `/v1`.

---

#### 2. Worked Example A — Mapping a `vLLM` / OpenAI-Compatible `curl` Command into the App

Suppose you have a local `vLLM` (or OpenAI-compatible) server running on port `8000` and this `curl` command works in your terminal:

```bash
curl http://localhost:8000/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "model": "/root/.cache/huggingface/hub/models--gaunernst--gemma-3-4b-it-int4-awq/snapshots/8f28faf05c382a2dd81a471090acdb23156eb354",
    "messages": [
      {"role": "user", "content": "Hello! Write a short poem in Persian about programming."}
    ],
    "max_tokens": 256
  }'
```

Here is **how every piece of that `curl` command maps into Private Chatbot**:

1. **Extract the Base URL from the `curl` URL:**
   - Original `curl` URL: `http://localhost:8000/v1/chat/completions`
   - Strip `/chat/completions`, **keep `/v1`** → **`http://localhost:8000/v1`**
   - *(If Private Chatbot itself is running inside a Docker container while vLLM runs on the host port `8000`, use `http://host.docker.internal:8000/v1` instead of `localhost`.)*
2. **Check `-H "Authorization: ..."`:**
   - Your `curl` has **no `Authorization` header**, meaning your vLLM server was started without `--api-key`.
   - Because the OpenAI SDK requires a non-empty key string to build the client, enter any placeholder such as **`EMPTY`** (or `local`) in the **API Key** field — vLLM ignores unauthenticated bearer tokens when `--api-key` is not enabled.
3. **Copy `"model"` verbatim:**
   - Copy the exact `"model"` value from the JSON payload:
     `/root/.cache/huggingface/hub/models--gaunernst--gemma-3-4b-it-int4-awq/snapshots/8f28faf05c382a2dd81a471090acdb23156eb354`
   - *(Pro tip for vLLM: If you add `--served-model-name gemma-3-4b` to your vLLM startup command, you can use the short alias `gemma-3-4b` instead of the long HuggingFace snapshot path.)*

**Option 1 — Configure per-chatbot in the Admin Panel (`/admin/chatbots` → New / Edit Chatbot):**

| Admin Form Field | Exact Value to Enter |
|---|---|
| **LLM Provider** | `OpenAI-Compatible (Custom)` (`OPENAI_COMPATIBLE`) |
| **Base URL** | `http://localhost:8000/v1` |
| **API Key** | `EMPTY` |
| **Model Name** | `/root/.cache/huggingface/hub/models--gaunernst--gemma-3-4b-it-int4-awq/snapshots/8f28faf05c382a2dd81a471090acdb23156eb354` |

**Option 2 — Or configure globally via Environment Variables (for chatbots using `GLOBAL` provider):**

```bash
AI_BASE_URL=http://localhost:8000/v1
AI_API_KEY=EMPTY
AI_CHAT_MODEL=/root/.cache/huggingface/hub/models--gaunernst--gemma-3-4b-it-int4-awq/snapshots/8f28faf05c382a2dd81a471090acdb23156eb354
AI_MAX_TOKENS=256
```

---

#### 3. Worked Example B — Connecting to a Local `Ollama` Model (`ollama list`)

Suppose `ollama list` on your machine shows:

```text
NAME           ID              SIZE      MODIFIED
qwen3.5:4b     d8b0f5e9760c    3.3 GB    4 hours ago
```

Enter these exact settings in **`/admin/chatbots`**:

| Admin Form Field | Exact Value to Enter |
|---|---|
| **LLM Provider** | `Ollama (Local)` (`OLLAMA`) |
| **Base URL** | `http://localhost:11434` *(no `/v1`, no `/api/chat`!)* |
| **Model Name** | `qwen3.5:4b` |
| **API Key** | *(leave empty)* |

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

> **URL rule for `OLLAMA`:** Provide **only `http://host:port`** (or `http://host.docker.internal:11434` when the app runs in Docker). Spring AI appends `/api/embed` automatically. A trailing `/v1` or `/api` is removed, but longer paths such as `/api/embed` are not.

Common Ollama embedding models and their exact dimensions:

| Model | `PGVECTOR_DIMENSIONS` | Notes |
|---|---|---|
| `bge-m3` | `1024` | Best multilingual & Persian retrieval accuracy |
| `mxbai-embed-large` | `1024` | High quality (primarily English) |
| `nomic-embed-text` | `768` | Fast, small memory footprint |
| `all-minilm` | `384` | Ultra-lightweight CPU model |

> **Input length:** A document section has 1800 to 2600 characters by default. Models with an input limit of 512 tokens, such as the `e5` family and `all-minilm`, refuse or silently shorten such sections. `mxbai-embed-large` also has this limit. Prefer a model with a longer input such as `bge-m3`, or lower `RAG_CHUNK_SIZE` and `RAG_CHUNK_MAX_SIZE` before indexing.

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

#### Option C — OpenAI-compatible API

```bash
AI_EMBEDDING_PROVIDER=OPENAI_COMPATIBLE
AI_EMBEDDING_BASE_URL=http://localhost:8001/v1
AI_EMBEDDING_API_KEY=apikey 283de96a-...
AI_EMBEDDING_MODEL=Embedding-3-Small
PGVECTOR_DIMENSIONS=1024
```

*(If `AI_EMBEDDING_BASE_URL` or `AI_EMBEDDING_API_KEY` is left blank in `OPENAI_COMPATIBLE` mode, it falls back to `AI_BASE_URL` / `AI_API_KEY`.)*

#### Changing the embedding model

Vectors produced by different embedding models live in incompatible vector spaces and **cannot be compared**, even when both models share the same output width (`PGVECTOR_DIMENSIONS`).

**Built-in Mismatch Detection:** The application records the active embedding fingerprint (`provider|model|dimensions`) in `app_settings` (`rag.embedding.fingerprint`). Whenever the runtime embedding configuration changes, full administrators see a prominent mismatch banner on `/admin/documents`. Running **Re-index all** updates the recorded fingerprint after queueing all native documents for re-embedding.

##### Case A — Same Vector Width (e.g., `1024 -> 1024`)
1. Take a full backup (`deploy/backup/`).
2. Update `AI_EMBEDDING_PROVIDER`, `AI_EMBEDDING_BASE_URL`, `AI_EMBEDDING_API_KEY`, and `AI_EMBEDDING_MODEL` (or increment `RAG_EMBEDDING_REVISION` when replacing weights under the same model name).
3. To avoid mixing legacy and new vectors while re-indexing runs, optionally clear existing embeddings before startup:
   ```sql
   BEGIN;
   TRUNCATE vector_store;
   UPDATE attachment_chunks SET embedding = NULL;
   COMMIT;
   ```
4. Start the application and click **Re-index all** (`POST /admin/documents/reindex-all`) on `/admin/documents`. All native files on disk (`data/` or S3) are re-embedded in the background while preserving categories, chatbot assignments, audience restrictions, and administrator-verified catalog entries.

##### Case B — Different Vector Width (e.g., `1024 -> 768` or `1536`)
Because Flyway `V2` creates `vector_store.embedding` and `attachment_chunks.embedding` once with the initial width and attaches HNSW indexes, changing dimensions requires resizing both columns and rebuilding the HNSW indexes:

1. Create a full backup (`deploy/backup/`) and stop the application.
2. Run the following SQL on PostgreSQL with your target width (example: `768`, maximum `2000` for pgvector HNSW):
   ```sql
   BEGIN;
   DROP INDEX IF EXISTS vector_store_embedding_idx;
   DROP INDEX IF EXISTS attachment_chunks_embedding_idx;

   TRUNCATE TABLE vector_store;
   UPDATE attachment_chunks SET embedding = NULL;

   ALTER TABLE vector_store ALTER COLUMN embedding TYPE vector(768);
   ALTER TABLE attachment_chunks ALTER COLUMN embedding TYPE vector(768);

   CREATE INDEX vector_store_embedding_idx
       ON vector_store USING hnsw (embedding vector_cosine_ops);
   CREATE INDEX attachment_chunks_embedding_idx
       ON attachment_chunks USING hnsw (embedding vector_cosine_ops);
   COMMIT;
   ```
   *(If your new model supports Matryoshka dimension truncation and the endpoint accepts the `dimensions` request parameter, you can alternatively keep the existing width by setting `AI_EMBEDDING_SEND_DIMENSIONS=true`, though re-indexing is still mandatory.)*
3. Update `AI_EMBEDDING_MODEL` and `PGVECTOR_DIMENSIONS`, start the application, and run **Re-index all** on `/admin/documents`. Until indexing finishes, keyword/exact search remains available for completed chunks while semantic search covers re-indexed documents.
4. **External API pre-embedded documents & private attachments:**
   - Documents pushed via `/api/v1/external/documents` with **pre-computed vectors** (`external://` paths) are not automatically re-embedded by the app; the upstream pipeline must switch to the same embedding model and re-ingest them.
   - Existing private chat attachments remain searchable by keywords and exact identifiers; users can re-upload a file if they need semantic search under the new embedding model.
5. **Recommended Staging Validation:** Before migrating production, restore a backup into a staging instance, switch the embedding model there, and compare retrieval and answer quality using the built-in **Answer-Quality Test Suite** (`/admin/tests`, Phase 16) before cutting over.

---

### Enterprise Quality, Guardrails, Workspace UX & Extended Charts (Phases 9.4 P4, 12, 15, 16)

- **Extended Offline Charts (Phase 9.4 P4):** In addition to `bar`, `line`, `pie`, `radar`, and `mixed`, the bundled ECharts renderer supports `horizontal_bar`, `stacked_bar`, `waterfall` (with exact server-side `BigDecimal` total calculation in `RichReply.normalizeChart`), `funnel`, and `gauge` (`value`, optional `target`/`min`/`max`/`unit`). Prompt instructions stay concise (one type-list line plus at most one example tailored to the user's request), the chart toolbar offers only data-compatible types, and PDF export renders both authorized PNG captures and clean Persian bordered fallback tables.
- **Chat Workspace Productivity (Phase 12):**
  - **Slash-Command Prompt Library (`/admin/prompts`, permission `ADMIN_MANAGE_PROMPTS`):** Manage global, department-scoped, or chatbot-scoped reusable prompt templates invoked by typing `/` in the chat composer (`GET /api/chat/prompts`). Includes one-click starter presets.
  - **Temporary Chat Mode:** Toggle temporary chat in the workspace header to run full authorized RAG, guardrails, and LLM streaming without persisting any `chat_sessions` or `chat_messages` rows in PostgreSQL (token usage is still recorded in the content-free `token_usage_ledger` and enforced against quotas).
  - **Personal Custom Instructions (`PATCH /api/chat/preferences/instructions`):** Users can store up to 1,000 characters of personal response style preferences applied strictly as lower-priority formatting guidance that never overrides system prompts, `documentsOnly`, or guardrails.
  - **Personal Conversation Folders (`PATCH /api/chat/session/{id}/folder`):** Assign personal folder tags to conversations and filter the sidebar with folder pills.
- **Policy Guardrails & Live Simulator (`/admin/guardrails`, permission `ADMIN_MANAGE_GUARDRAILS`, Phase 15):**
  - Define deterministic rules supporting `ALLOW`, `SOURCE_ONLY`, `REDACT`, `REFER`, and `REFUSE` actions in `OBSERVE` (audit-only) or `ENFORCE` mode across incoming questions, outgoing answers, or both.
  - Built-in offline checksum PII detectors: Iranian 10-digit National ID (mod-11), 16-digit Bank Card (Luhn), Iranian Sheba IBAN (`IR` + 24 digits, ISO-13616 mod-97), and Iranian mobile numbers, plus Persian-normalized keywords and bounded regex patterns.
  - Strictest-rule resolution (`REFUSE > REFER > REDACT > SOURCE_ONLY > ALLOW`), one-click starter presets (installed in safe `OBSERVE` mode), a live dry-run **Policy Simulator** (`POST /admin/guardrails/simulate`), and a **content-free** audit log (`guardrail_events`) that never stores sensitive matched PII.
- **Per-Chatbot Answer-Quality Test Suite (`/admin/tests`, permission `ADMIN_MANAGE_TESTS`, Phase 16):**
  - Maintain isolated golden test questions per chatbot (with expected sources, required facts, or `expectNoAnswer` hallucination checks), import/export JSON compatible with `golden-questions.json`, and promote real user feedback rows directly from `/admin/feedback` via **Add to test questions**.
  - Execute non-blocking background runs in `SOURCES_ONLY` or `SOURCES_AND_ANSWERS` mode through the exact live `ChatService.openEvidence` + `LlmService` pipeline without creating chat sessions, messages, or charging user token quotas.
  - Whole-number boundary fact scoring (e.g., `26` never matches `126` after Persian/Arabic digit and separator normalization), manual reviewer PASS/FAIL overrule, and **side-by-side run comparison** highlighting improved, regressed, and unchanged questions.


---

### Common configuration scenarios

**Scenario 1 — OpenAI-compatible API for both chat and embedding:**
```bash
AI_BASE_URL=http://localhost:8001/v1
AI_API_KEY=apikey 283de96a-...
AI_CHAT_MODEL=DeepSeek-R1-distill-qwen-32b

AI_EMBEDDING_PROVIDER=OPENAI_COMPATIBLE
AI_EMBEDDING_BASE_URL=http://localhost:8001/v1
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
│       ├── app/            — Multi-stage Java 25 Dockerfile, application Compose, behind-nginx overlay, and .env.example
│       ├── app-tika/       — All-in-one Java 25 + embedded Apache Tika 4.1 image (127.0.0.1 loopback only) + behind-nginx overlay
│       ├── nginx/          — Hardened Nginx HTTPS reverse proxy (TLS 1.2/1.3, SSE-safe streaming, isolated proxy network)
│       └── tools/
│           ├── vllm/       — Sample GPU vLLM OpenAI-compatible inference stack (.env.example + Compose)
│           └── tika/       — Standalone two-lane Apache Tika 4.1 stack (text + Persian/English OCR)
├── ProdLogs/               — runtime logs (git-ignored)
│   └── ArchiveLog/         — daily compressed log archives
├── .dockerignore
├── pom.xml
├── AGENTS.md               — mandatory guidelines for AI coding agents / vibe coding
├── CLAUDE.md               — architecture reference & developer conventions
└── README.md
```

## API Endpoints

### Authentication & OTP Sign-In
| Method | Path                 | Description                                                                 |
|--------|----------------------|-----------------------------------------------------------------------------|
| GET    | /login               | Login page (shows mobile-OTP tab only when enabled by an administrator)     |
| POST   | /login/otp/request   | Request a mobile-only OTP code (returns 404/refused if mobile login is off) |
| POST   | /login/otp/verify    | Verify a second-step or mobile-only OTP code and complete sign-in           |
| POST   | /login/otp/resend    | Resend a pending OTP challenge subject to cooldown and rate limits          |
| POST   | /logout              | Logout (CSRF-protected)                                                     |
| GET, POST | /register            | Ask for access without an account. 404 unless registration and mobile sign-in are on |
| GET, POST | /account/access      | Ask for a further chatbot as a signed-in user |

### Public Unauthenticated Chatbots (only active when `PUBLIC_CHAT_ENABLED=true`)
| Method | Path                             | Description                                                                   |
|--------|----------------------------------|-------------------------------------------------------------------------------|
| GET    | /public/chat/{slug}              | Isolated anonymous chat UI for a published public chatbot                     |
| POST   | /api/public/chat/{slug}/stream   | Public SSE token stream (session token cap, daily cap, per-IP rate limit)     |
| POST   | /api/public/chat/{slug}/send     | Synchronous JSON turn for a published public chatbot                          |
| POST   | /api/public/chat/{slug}/reset    | Clear visible message history while preserving the non-resettable token count |
| GET    | /api/public/chat/{slug}/status   | Read remaining session/daily budget metadata                                  |

### Chat UI
| Method | Path                | Description                       |
|--------|---------------------|-----------------------------------|
| GET    | /chat               | Chat home (no bot selected)       |
| GET    | /chat/{chatbotId}   | Open bot; optional `?sessionId=X` |

### Chat REST & SSE API (CSRF-protected — frontend sends `X-XSRF-TOKEN` / `X-CSRF-TOKEN` header)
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
| GET, POST | /account/password | Change the own local password (page, CSRF protected). Refused for Active Directory only accounts |
| PUT    | /api/chat/message/{id}/feedback | Rate an own assistant reply (`CHAT_FEEDBACK`): `helpful`, optional `reason` and `comment` |
| DELETE | /api/chat/message/{id}/feedback | Withdraw the rating |
| GET    | /api/chat/attachments/{id}/download | Download the owner's file. Images require `CHAT_DOWNLOAD_IMAGE`; documents require `CHAT_DOWNLOAD_ATTACHMENT` |
| GET    | /api/chat/attachments/{id}/thumbnail | Local PNG thumbnail for the owner when `CHAT_VIEW_IMAGE_THUMBNAIL` is granted |
| GET    | /api/chat/attachments/{id}/ocr | Stored OCR text for the owner when `CHAT_VIEW_OCR_TEXT` is granted |

### External RAG & pgVector Ingestion API (`API Key` required: `Authorization: Bearer pck_...` or `X-API-Key: pck_...`)
| Method | Path                                  | Description |
|--------|---------------------------------------|-------------|
| GET    | /api/v1/external/health               | Verify API key and return expected `pgvectorDimensions` |
| POST   | /api/v1/external/documents            | Upload multipart `file` + pre-embedded `payload` JSON (or JSON body); returns `documentId` |
| POST   | /api/v1/external/documents/json       | Pure JSON ingestion of pre-embedded chunks (and optional `fileBase64`) |
| GET    | /api/v1/external/documents            | List ingested documents and chunk counts |
| GET    | /api/v1/external/documents/{id}       | Inspect a single document by `documentId` |
| DELETE | /api/v1/external/documents/{id}       | Delete both physical file in `data/` and all `vector_store` rows by `documentId` |

### Admin Panel (Permission-driven: `ROLE_ADMIN` full access; `ROLE_DEPT_ADMIN` & custom groups scoped by granted permissions)
| Method | Path                            | Description |
|--------|---------------------------------|-------------|
| GET    | /admin                          | Dashboard with entity & token usage analytics |
| GET    | /admin/documents                | RAG Knowledge Base upload & per-chatbot assignment UI |
| GET    | /admin/documents/status         | Live JSON totals, and the job state of the documents in `ids` |
| POST   | /admin/documents/upload         | Upload files to `data/` and enqueue RAG extraction |
| POST   | /admin/documents/upload-file    | Upload one file and return JSON. The dialog sends a multi-file selection through this route |
| POST   | /admin/documents/delete         | Delete the selected documents. Access is checked for each document |
| POST   | /admin/documents/validity | Mark selected documents as `VALID`, `SUPERSEDED` or `DRAFT`, or return them to `AUTO` |
| POST   | /admin/documents/enabled        | Enable or disable the selected documents without deleting them |
| POST   | /admin/documents/{id}/assign    | Update global or per-chatbot RAG scope |
| GET    | /admin/documents/categories     | Document categories. Adding is open to document managers |
| POST   | /admin/documents/categories/save | Add a category. Renaming one needs `ROLE_ADMIN` |
| POST   | /admin/documents/categories/{id}/delete | Delete an unused category (`ROLE_ADMIN` only) |
| POST   | /admin/documents/category       | Add a category to the selected documents or remove it |
| GET    | /admin/access                   | Access requests and members (`ROLE_ADMIN` or a chatbot manager) |
| POST   | /admin/access/requests/{id}/approve, /reject | Decide a request |
| POST   | /admin/access/members/add, /admin/access/members/{id}/limit, /admin/access/members/{id}/remove | Manage members |
| GET    | /admin/access/people, /admin/access/documents | JSON suggestions for the access dialog, for one `chatbotId` |
| POST   | /admin/documents/{id}/reindex   | Re-queue document for extraction and embedding (`ROLE_ADMIN` only) |
| POST   | /admin/documents/reindex-all    | Queue native documents for background re-chunking and re-embedding (`ROLE_ADMIN` only) |
| POST   | /admin/documents/{id}/delete    | Delete vector chunks, `data/` file, and DB record |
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
| GET    | /admin/users                    | User management, per-user token quota overrides, and bulk Excel import |
| POST   | /admin/users/create             | Create a user |
| GET    | /admin/users/import-template    | Download sample offline Excel (`.xlsx`) template for bulk user import |
| GET    | /admin/users/import             | Import form for groups with `ADMIN_IMPORT_USERS` but without the account list |
| POST   | /admin/users/import             | Bulk import users from `.xlsx` (`ROLE_ADMIN`, `ADMIN_MANAGE_USERS`, or `ADMIN_IMPORT_USERS`) |
| POST   | /admin/users/{id}/update        | Update user roles, departments, login type, and token limits |
| POST   | /admin/users/{id}/toggle        | Enable/disable a user |
| POST   | /admin/users/{id}/delete        | Delete a user without related data. Others can only be disabled |
| GET    | /admin/access                   | Access requests, per-user chatbot enable/disable & document limits, and role-group document limits |
| POST   | /admin/access/members/{id}/toggle | Enable or block a user's access to a chatbot (overrides department access) |
| POST   | /admin/access/roles/save        | Set category and/or single-document RAG allowlists for a role group on a chatbot |
| GET    | /tickets, /tickets/{id}         | End-user support ticket portal (`TICKET_USE`) |
| GET    | /admin/tickets, /admin/tickets/{id} | Admin & chatbot/department manager support ticket queue (`ADMIN_MANAGE_TICKETS` / `DEPT_MANAGE_TICKETS`) |
| GET    | /admin/roles                    | Built-in & custom role groups, permission matrix, cloning, and group token limits |
| POST   | /admin/roles/save               | Create or update a custom role group or built-in group quota |
| POST   | /admin/roles/clone              | Clone any built-in or custom group into a new editable group |
| POST   | /admin/roles/{id}/delete        | Delete a custom role group |
| GET    | /admin/api-keys                 | External ingestion API key management (`pck_...`, SHA-256 hashed) |
| POST   | /admin/api-keys/create          | Generate a new API key (raw token displayed once) |
| POST   | /admin/api-keys/{id}/toggle     | Enable or disable an API key |
| POST   | /admin/api-keys/{id}/delete     | Permanently revoke an API key |
| GET    | /admin/settings                 | Global token quotas, brand settings, OTP webhook config, and public-chat limits |
| POST   | /admin/settings/save            | Update global token quota settings at runtime |
| POST   | /admin/settings/brand           | Update the product name, tagline, and login mark |
| POST   | /admin/settings/otp             | Configure OTP webhook settings and independent mobile-only login toggle |
| POST   | /admin/settings/otp/test        | Send a test OTP webhook payload to verify connectivity and signature |
| POST   | /admin/settings/public-chat     | Configure global public-chatbot daily budget, IP rate limits, and concurrency |
| GET    | /brand/logo                     | Public PNG of the administrator-chosen login mark |
| GET    | /admin/chats                    | Conversation audit & message monitoring across users (`ADMIN_AUDIT_CHATS`) |
| GET    | /admin/departments              | Hierarchical department management |
| POST   | /admin/departments/save         | Create or update a department & optional parent |
| POST   | /admin/departments/{id}/delete  | Delete a leaf department |
| GET    | /admin/chatbots                 | Chatbot list. A department manager can open it for chatbots in their department tree |
| POST   | /admin/chatbots/save            | Create or update a chatbot (`ROLE_ADMIN`). A delegated settings grant may save operational fields only |
| POST   | /admin/chatbots/{id}/toggle     | Enable/disable a chatbot. A department manager may toggle only a chatbot in their department tree |
| POST   | /admin/chatbots/{id}/delete     | Delete a chatbot without related data (`ROLE_ADMIN` only) |

## Logging

- **Active log:** `ProdLogs/app.log`
- **Daily archives:** `ProdLogs/ArchiveLog/app.YYYY-MM-DD.log.gz`
- Retention: 90 days / 2 GB maximum
- App-level logging at DEBUG (includes stacktraces on errors); root at INFO
- `ProdLogs/` is listed in `.gitignore` and will not be committed

## Building the Project & Docker Images (From Repository Root)

Every command below is designed to run **directly from the project root directory** (`private-chatbot/`) — **no `cd` into subdirectories is required**.

### Image Selection Overview

| Deployment Variant | Dockerfile | Default Image Tag | Build Command (from repo root, after `mvn clean package -DskipTests`) | When to Use |
|---|---|---|---|---|
| **App only** | `deploy/docker/app/Dockerfile` | `private-chatbot:1.0.0` | `docker build --target prebuilt -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .` | Run alongside standalone Tika (`deploy/docker/tools/tika/`) or external extraction services |
| **All-in-One App + Internal Tika** | `deploy/docker/app-tika/Dockerfile` | `private-chatbot-tika:1.0.0` | `docker build --target prebuilt -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:1.0.0 .` | Single container with private loopback-only Tika (`127.0.0.1:9998`/`9999`), zero external Tika exposure |
| **Standalone Tika (Persian OCR)** | `deploy/docker/tools/tika/Dockerfile` | `private-chatbot/tika:4.1.0-1-fas` | `docker build -f deploy/docker/tools/tika/Dockerfile -t private-chatbot/tika:4.1.0-1-fas deploy/docker/tools/tika` | Dedicated two-lane Tika container stack (`deploy/docker/tools/tika/`) |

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
docker build --target prebuilt -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .
```

If using an internal / air-gapped registry mirror for the JRE base image:

```bash
docker build --target prebuilt --build-arg RUNTIME_IMAGE=registry.local/library/eclipse-temurin:25-jre-noble -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .
```

*(Optional — Full source build inside Docker when you have NOT run `mvn clean package` beforehand:)*

```bash
docker build -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .
```

---

### 3. Build the Standalone Apache Tika (Persian OCR + JPEG 2000) Docker Image (`docker build`)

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

### 4. Build the All-in-One Application + Internal Apache Tika Docker Image (`deploy/docker/app-tika`)

If you prefer a **single container** that bundles both the Spring Boot application (Java 25) and Apache Tika 4.1 (text + Persian/English OCR) with **zero external Tika network exposure**, use `deploy/docker/app-tika/Dockerfile` (see [`deploy/docker/app-tika/README.md`](./deploy/docker/app-tika/README.md) for the full standalone reference).

Inside this image:
- Both `tika-text` (`127.0.0.1:9998`) and `tika-ocr` (`127.0.0.1:9999`) bind **strictly to loopback (`127.0.0.1`)**.
- Neither port `9998` nor `9999` is exposed in the `Dockerfile` or published in `docker-compose.yml` — **only the Spring Boot application inside the container can reach Tika**.
- The container exposes **only** port `8081` and runs as a non-root user (`appuser`).

After running `mvn clean package -DskipTests`, build directly from the **repository root** (no `cd` required):

```bash
# Single-line command from project root using pre-built target/*.jar (recommended)
docker build --target prebuilt -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:1.0.0 .
```

With an internal / air-gapped registry mirror:

```bash
docker build --target prebuilt \
  --build-arg TIKA_BASE_IMAGE=registry.local/apache/tika:4.1.0-1-full \
  --build-arg RUNTIME_IMAGE=registry.local/library/eclipse-temurin:25-jre-noble \
  -f deploy/docker/app-tika/Dockerfile \
  -t private-chatbot-tika:1.0.0 .
```

*(Optional — Full multi-stage source build inside Docker when you have NOT run `mvn clean package` beforehand:)*

```bash
docker build -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:1.0.0 .
```

Verify that both Persian/English OCR and Java 25 are bundled inside the built image:

```bash
docker run --rm --entrypoint tesseract private-chatbot-tika:1.0.0 --list-langs
docker run --rm --entrypoint /opt/java25/bin/java private-chatbot-tika:1.0.0 -version
```

---

### 5. Export & Load Images for Air-Gapped Servers (`docker save` / `docker load`)

To move the built images to an isolated offline server:

```bash
# Option A — Separate app + Tika deployment
docker save -o private-chatbot-app.tar private-chatbot:1.0.0
docker save -o private-chatbot-tika-tool.tar private-chatbot/tika:4.1.0-1-fas

# Option B — All-in-one app + internal Tika deployment (single image)
docker save -o private-chatbot-all-in-one.tar private-chatbot-tika:1.0.0

# On the air-gapped target server
docker load -i private-chatbot-all-in-one.tar
```

---

## Docker Deployment (`deploy/docker`)

The [deployment guide](deploy/README.md) explains the settings, keys, default passwords and checks for production.

All Compose stacks under `deploy/docker/` can also be started **directly from the project root** without `cd`:

1. **Database — PostgreSQL 18.7 + pgVector (`deploy/docker/db/`):**
   ```bash
   cp deploy/docker/db/.env.example deploy/docker/db/.env
   docker compose -f deploy/docker/db/docker-compose.yml --env-file deploy/docker/db/.env up -d
   ```

2. **Option A — All-in-One Application + Internal Apache Tika (`deploy/docker/app-tika/`):**
   - Recommended when you want a single container where Apache Tika (`127.0.0.1:9998` / `127.0.0.1:9999`) is strictly private inside the container and unreachable from the host or Docker network. See [`deploy/docker/app-tika/README.md`](./deploy/docker/app-tika/README.md) for sizing and verification details.
   - Start with Docker Compose using the `private-chatbot-tika:1.0.0` image built in Step 4:
   ```bash
   cp deploy/docker/app-tika/.env.example deploy/docker/app-tika/.env
   docker compose -f deploy/docker/app-tika/docker-compose.yml --env-file deploy/docker/app-tika/.env up -d --no-build
   ```
   - Or run directly with `docker run` (exposing only port `8081`):
   ```bash
   docker run -d \
     --name private-chatbot-app-tika \
     --network private-chatbot-net \
     -p 8081:8081 \
     -v "$(pwd)/ProdLogs:/app/ProdLogs" \
     -v "$(pwd)/data:/app/data" \
     -e DB_URL=jdbc:postgresql://private-chatbot-db:5432/chatbot_db \
     -e DB_USERNAME=postgres \
     -e DB_PASSWORD=change_me_strong_password \
     -e AI_BASE_URL=http://host.docker.internal:8001/v1 \
     -e AI_API_KEY=changeme \
     -e AI_CHAT_MODEL=Llama-4-Maverick-17B-128E-Instruct-FP8 \
     --add-host=host.docker.internal:host-gateway \
     private-chatbot-tika:1.0.0
   ```

3. **Option B — Separate Application (`deploy/docker/app/`) + Standalone Tika (`deploy/docker/tools/tika/`):**
   - Use this layout when scaling the app and Tika independently or sharing Tika with other internal containers.
   - Start the application using the `private-chatbot:1.0.0` image built in Step 2 (or loaded via `docker load`):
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
     -v "$(pwd)/data:/app/data" \
     -e DB_URL=jdbc:postgresql://private-chatbot-db:5432/chatbot_db \
     -e DB_USERNAME=postgres \
     -e DB_PASSWORD=change_me_strong_password \
     -e AI_BASE_URL=http://host.docker.internal:8001/v1 \
     -e AI_API_KEY=changeme \
     -e AI_CHAT_MODEL=Llama-4-Maverick-17B-128E-Instruct-FP8 \
     --add-host=host.docker.internal:host-gateway \
     private-chatbot:1.0.0
   ```

4. **Optional — Nginx HTTPS Reverse Proxy & Internal-Only Spring Boot Lockdown (`deploy/docker/nginx/`):**
   - Places a hardened Nginx container (`80` → `443` HTTPS, TLS 1.2/1.3, HSTS, SSE `proxy_buffering off`, `60m` upload cap) in front of Spring Boot on an isolated Docker network (`private-chatbot-proxy-net`) so Nginx cannot reach PostgreSQL and **Spring Boot port `8081` is completely unreachable from outside Docker**.
   - Place `fullchain.pem` and `privkey.pem` under `deploy/docker/nginx/certs/`, then run from the repository root (see [`deploy/docker/nginx/README.md`](./deploy/docker/nginx/README.md) for all details):
   ```bash
   # 1. Start Nginx HTTPS proxy (creates private-chatbot-proxy-net)
   cp deploy/docker/nginx/.env.example deploy/docker/nginx/.env
   docker compose -f deploy/docker/nginx/docker-compose.yml --env-file deploy/docker/nginx/.env up -d

   # 2. Start Spring Boot locked down behind Nginx (clears host port 8081 + enables SESSION_COOKIE_SECURE=true)
   #    For all-in-one app-tika:
   docker compose -f deploy/docker/app-tika/docker-compose.yml \
     -f deploy/docker/app-tika/compose.behind-nginx.yml \
     --env-file deploy/docker/app-tika/.env up -d --no-build

   #    Or for separate app:
   docker compose -f deploy/docker/app/docker-compose.yml \
     -f deploy/docker/app/compose.behind-nginx.yml \
     --env-file deploy/docker/app/.env up -d --no-build
   ```

5. **Companion AI & Extraction Tools (`deploy/docker/tools/`):**
   - **Standalone Apache Tika 4.1 Text & Persian/English OCR (`deploy/docker/tools/tika/`):** Uses the `private-chatbot/tika:4.1.0-1-fas` image built in Step 3 (`tika-text` on `:9998`, `tika-ocr` on `:9999`). Only needed with Option B above (not needed with `app-tika`). See [`deploy/docker/tools/tika/README.md`](./deploy/docker/tools/tika/README.md) for details.
     ```bash
     cp deploy/docker/tools/tika/.env.example deploy/docker/tools/tika/.env
     docker compose -f deploy/docker/tools/tika/docker-compose.yml --env-file deploy/docker/tools/tika/.env up -d --no-build
     ```
   - **Local vLLM GPU Inference Server (`deploy/docker/tools/vllm/`):**
     ```bash
     cp deploy/docker/tools/vllm/.env.example deploy/docker/tools/vllm/.env
     docker compose -f deploy/docker/tools/vllm/docker-compose.yml --env-file deploy/docker/tools/vllm/.env up -d
     ```

### Linux Host Bind-Mount Volume Permissions (`chown` & `chmod`)

The application containers (`private-chatbot:1.0.0` and `private-chatbot-tika:1.0.0`) run strictly as a non-root user (**UID `10001`**, **GID `10001`**). On Linux hosts, Docker bind-mounted directories must be created and owned by the matching container UID/GID before starting Compose, otherwise writes to logs or uploaded documents fail with `Permission denied`:

| Stack / Path | Container User (UID:GID) | Required Linux Commands |
|---|---|---|
| **App / App-Tika:** `./ProdLogs`, `./data` | `appuser` (`10001:10001`) | `mkdir -p ProdLogs/ArchiveLog data && sudo chown -R 10001:10001 ProdLogs data && sudo chmod 750 ProdLogs data` |
| **App / App-Tika (optional AD/LDAPS truststore):** `./certs/ad-truststore.p12` | `appuser` (`10001:10001`) | `sudo chown 10001:10001 ad-truststore.p12 && sudo chmod 600 ad-truststore.p12` |
| **PostgreSQL 18.7 (only if switching from named volume to a host bind-mount):** `/srv/pgdata:/var/lib/postgresql` | `postgres` (`999:999`) | `sudo mkdir -p /srv/pgdata && sudo chown -R 999:999 /srv/pgdata && sudo chmod 700 /srv/pgdata` |
| **PostgreSQL init script:** `deploy/docker/db/init-pgvector.sql` | read-only (`:ro`) | `chmod 644 deploy/docker/db/init-pgvector.sql` |
| **Nginx TLS certs:** `deploy/docker/nginx/certs/` | master `root` / worker `nginx` (`101:101`) | `mkdir -p deploy/docker/nginx/certs && sudo chown -R root:root deploy/docker/nginx/certs && sudo chmod 755 deploy/docker/nginx/certs && sudo chmod 644 deploy/docker/nginx/certs/fullchain.pem && sudo chmod 600 deploy/docker/nginx/certs/privkey.pem` |
| **vLLM cache:** `deploy/docker/tools/vllm/storage` | `root` (`0:0`) | `mkdir -p deploy/docker/tools/vllm/storage && chmod 755 deploy/docker/tools/vllm/storage` |

> **SELinux hosts (RHEL, Rocky Linux, AlmaLinux, CentOS):** When SELinux is enforcing, either append `:Z` to writable bind mounts in Compose (e.g. `- ../../../data:/app/data:Z`) or label the host directories once with `sudo chcon -Rt svirt_sandbox_file_t ProdLogs data`.

## Backup and restore

[`deploy/backup`](./deploy/backup/README.md) holds scripts for Linux and Windows that save the database and the `data` folder together, delete old backups and restore into a new database. Test a restore before the application goes into production.

## Offline Deployment

Bootstrap CSS/JS and Bootstrap Icons are bundled as Maven WebJars — no internet connection is needed at runtime. WebJar resources are served at `/webjars/**` by Spring Boot automatically.

Spring Boot serves the bundled Vazirmatn variable font from `/fonts/vazirmatn/Vazirmatn-Variable.woff2`. Its SIL Open Font License is included alongside the font.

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

### OTP Webhook Sign-In

Optional one-time passcode (OTP) delivery is configured at **`/admin/settings`** and per-user at **`/admin/users`**:

- **Webhook delivery & integrity:** Outbound OTP requests are POSTed as JSON to an internal SMS/notification webhook URL with an `X-OTP-Signature` (`HMAC-SHA256`) header. The shared webhook secret is encrypted at rest with AES-256-GCM using `APP_OTP_ENCRYPTION_KEY`. Outbound webhook URLs are validated against SSRF (rejecting embedded credentials, `0.0.0.0`, `::`, and link-local `169.254.0.0/16` metadata ranges).
- **Per-user OTP modes (`/admin/users`):**
  - `NONE` — standard password sign-in.
  - `SECOND_STEP` — requires a valid local or Active Directory password first, then verifies a one-time code sent to the user's unique registered mobile number.
  - `ONLY` — passwordless mobile-number sign-in (blocked for Active Directory-only accounts `loginType=2`, and requires a unique mobile number).
- **Independent admin toggle for mobile-only sign-in:** `otpMobileLoginEnabled` in `/admin/settings` defaults to **`false`** (fail-closed). When disabled, the mobile-login tab is omitted from `/login` and direct requests to `/login/otp/request`, `/login/otp/verify`, and `/login/otp/resend` for mobile-only flows are rejected server-side.
- **Challenge security:** Codes are stored as HMAC hashes in `otp_challenges` with expiry, resend cooldown, max-attempt lockout, and session ID rotation upon successful sign-in.
- **Unknown numbers:** Mobile-only sign-in gives the same answer for a registered and an unknown number in every step, also when the delivery fails or the account is locked. The real reason is in the log. The code is sent in the background, so the response time does not reveal it either.

## Isolated Public Unauthenticated Chatbots

Public unauthenticated chatbots allow publishing selected assistants at `/public/chat/{slug}` without requiring user sign-in, under strict defense-in-depth controls:

- **Deployment-level fail-closed kill switch:** Controlled by `PUBLIC_CHAT_ENABLED` (`app.public-chat.enabled`, default **`false`**). When `false`, every `/public/chat/**` and `/api/public/chat/**` route returns `404` and administrators cannot enable public chatbots from the UI.
- **Strict RAG isolation:** Public chatbots execute RAG searches exclusively over documents explicitly assigned to that chatbot (`SCOPED`). Global/shared internal documents (`GLOBAL`) and documents belonging to other chatbots are never visible to public sessions.
- **Abuse & cost controls:** Configurable per-bot and combined global daily token budgets (`/admin/settings` and `/admin/chatbots`), non-resettable per-session token caps (clearing chat history does not reset session spend), per-IP hourly request rate limits, and a dedicated public concurrency cap.

### High-Concurrency Tuning (100+ Concurrent Users on High-VRAM GPUs)

When backed by a high-capacity local GPU server (e.g., 100 GB VRAM running vLLM with `--max-num-seqs=128`), the application configures a 256-request OkHttp dispatcher, a 128-connection keep-alive pool, lock-free `LlmService` client cache hits, compiled in-memory guardrail caching with ReDoS step bounds, `hibernate.default_batch_fetch_size=50`, and composite PostgreSQL indexes (`V21`). Recommended environment overrides for 100 concurrent active users:

```env
LLM_MAX_CONCURRENT_REQUESTS=100
LLM_MAX_CONCURRENT_PER_USER=3
DB_POOL_SIZE=64
```

Ensure PostgreSQL `max_connections` is at least `200` (greater than `DB_POOL_SIZE` multiplied by the number of application replicas plus maintenance overhead).

## Security Notes

- Change the default admin password immediately after first login. Every user with a local password can change it at `/account/password`, from the account menu. The entry is hidden for Active Directory only accounts. The new password needs at least 8 characters, other sessions of the account end, and wrong current passwords count towards the sign-in lockout
- External ingestion API keys (`/admin/api-keys`, `pck_<keyId>_<secret>`) are hashed with **SHA-256** and verified in constant time — raw tokens are shown only once at creation and never stored in plaintext
- Model keys of chatbots are encrypted in the database. See [Encryption of model keys](#encryption-of-model-keys)
- Give the report database account `SELECT` on approved views only. See [Database reports](#database-reports)
- Every request reads the account again (`CurrentAccessFilter`). A disabled or deleted account, a new password and a changed sign-in method end the session with the next request, and changed groups apply without a new sign-in. An answer that is already being written is still finished
- **CSRF protection:** Enforced on all browser forms **and** all authenticated `/api/chat/**` routes (frontend scripts include the CSRF token header automatically). Only stateless API-key endpoints (`/api/v1/external/**`) and unauthenticated public chatbot endpoints (`/api/public/chat/**`) are exempt from CSRF
- **Security headers & session cookies:** Every response sets strict `Content-Security-Policy`, `Permissions-Policy`, `X-Content-Type-Options: nosniff`, `Referrer-Policy`, and `X-Frame-Options: DENY`. Session cookies use `HttpOnly`, `SameSite=Lax`, cookie-only tracking, and optional `SESSION_COOKIE_SECURE=true` behind HTTPS. Stack traces and internal error details are suppressed from HTTP error responses

## License

Private / internal use. Not for public distribution.
