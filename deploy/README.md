# Production deployment guide

Which settings a production server needs, how to create the keys, and what to check before users sign in. The complete list of variables is in [README.md](../README.md#environment-variables). Every variable is also explained in `deploy/docker/app/.env.example` and `deploy/docker/app-tika/.env.example`.

## 1. Where to put the settings

Every setting has a line in `application.properties` such as `app.registration.enabled=${REGISTRATION_ENABLED:false}`. The name in capitals can be set in one of these ways. The first one that has a value wins:

1. **Environment variable.** Docker Compose reads them from the `.env` file of the stack.
2. **File next to the JAR.** Create `application.properties` in the folder from which the JAR starts, or in its `config` folder. Both forms work there: `REGISTRATION_ENABLED=true` or `app.registration.enabled=true`.
3. **The `application.properties` inside the JAR.** It holds the defaults. Do not put passwords there, because the file is in Git and in every image.

Every change needs a restart, except the settings that are on `/admin/settings`.

**Docker (Linux or Windows):** copy `.env.example` to `.env` in `deploy/docker/app` or `deploy/docker/app-tika`, edit it and start the stack.

**JAR on Linux with systemd:** put `NAME=value` lines into `/etc/private-chatbot/app.env` and refer to the file in the service.

```ini
[Service]
User=chatbot
WorkingDirectory=/opt/private-chatbot
EnvironmentFile=/etc/private-chatbot/app.env
ExecStart=/usr/bin/java -XX:MaxRAMPercentage=75 -Dfile.encoding=UTF-8 -jar private-chatbot.jar
Restart=on-failure
```

```bash
sudo chown root:chatbot /etc/private-chatbot/app.env
sudo chmod 640 /etc/private-chatbot/app.env
```

**JAR on Windows:** create `C:\private-chatbot\config\application.properties`, start the JAR from `C:\private-chatbot`, and let only administrators and the service account read the file:

```powershell
icacls C:\private-chatbot\config\application.properties /inheritance:r /grant "Administrators:F" "SYSTEM:F" "YOUR_SERVICE_ACCOUNT:R"
```

In a `.properties` file write every backslash twice, or use `/` in Windows paths.

## 2. Create random keys

One command creates one key. Run it again for each key, and never use the same key twice.

Linux, 32 random bytes as Base64:

```bash
openssl rand -base64 32
```

Linux without OpenSSL:

```bash
head -c 32 /dev/urandom | base64
```

Windows PowerShell 5.1 or newer:

```powershell
$b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); [Convert]::ToBase64String($b)
```

For a **database password** use letters and digits only, so that no character has a special meaning in `.env`, a URL or a shell.

```bash
openssl rand -hex 24
```

```powershell
$b = New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); -join ($b | ForEach-Object { $_.ToString('x2') })
```

| Key | Where | When it is lost or changed |
|---|---|---|
| `APP_MODEL_KEY_ENCRYPTION_KEY` | Environment | The model key of every chatbot must be entered again. Set it **before** the first chatbot key is saved |
| `APP_OTP_ENCRYPTION_KEY` | Environment | The webhook secret must be entered again in `/admin/settings`. If the variable is empty, the application creates `data/security/otp.key` |
| Webhook secret | `/admin/settings` | Enter the same new value in the SMS service |
| `DB_PASSWORD` | Environment, and the database | See section 4 |

Keep a copy of the keys in a password manager. A database backup without them cannot read the encrypted values, and a copy in the same folder as the backup protects nothing.

## 3. Settings for production

### Must be set

| Variable | Value |
|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Connection to PostgreSQL with pgvector |
| `AI_BASE_URL` | Chat model. An OpenAI-compatible address ends with `/v1` |
| `AI_API_KEY` | Key of that server. Any text if the server needs none |
| `AI_CHAT_MODEL` | Exact model name on the server |
| `AI_CONTEXT_TOKENS` | Real context window of the model, for example `max_model_len` of vLLM. A higher value makes long questions fail |
| `AI_EMBEDDING_PROVIDER` | `OPENAI_COMPATIBLE` or `OLLAMA` |
| `AI_EMBEDDING_BASE_URL`, `AI_EMBEDDING_MODEL`, `AI_EMBEDDING_API_KEY` | Embedding server |
| `PGVECTOR_DIMENSIONS` | Output size of the embedding model, at most 2000. It is used when the database is created. A later change needs the steps in "Changing the embedding model" of the README |
| `APP_MODEL_KEY_ENCRYPTION_KEY` | Own random key. The built-in value is public |
| `SESSION_COOKIE_SECURE` | `true` behind HTTPS. With plain HTTP keep `false`, or nobody can sign in |
| `CAPTCHA_ENABLED` | `true` (default) enforces the 100% offline 5-digit numeric PNG CAPTCHA on login, mobile OTP, and registration |

For Ollama use `OLLAMA_BASE_URL`, `OLLAMA_MODEL` and `OLLAMA_CONTEXT_TOKENS`.

### Recommended

| Variable | Value |
|---|---|
| `APP_OTP_ENCRYPTION_KEY` | Own random key, if one-time codes are used |
| `LLM_ALLOWED_HOSTS` | Hosts that a chatbot may use as its own model server, for example `vllm01,10.0.0.5`. Empty allows every host |
| `QUOTA_GLOBAL_DAILY_TOKENS` | Daily token limit of a user without another limit. `0` is unlimited |
| `LLM_MAX_CONCURRENT_REQUESTS`, `LLM_MAX_CONCURRENT_PER_USER` | Answers at the same time in total (16) and for one account (4). Set the total to what the model server can really handle |
| `DB_POOL_SIZE` | Higher than `LLM_MAX_CONCURRENT_REQUESTS`. Default `24` |
| `APP_DATA_DIR`, `LOG_PATH` | Folders for files and logs, when the JAR runs without Docker |
| `APP_TIME_ZONE` | Default `Asia/Tehran`. Set it as an environment variable, and do not change it later, because stored times have no zone. Compose fills it from `TZ` |
| `CHAT_ATTACHMENT_RETENTION_DAYS` | Days until private chat files are deleted. `0` keeps them |
| `REPORT_DB_*`, `AD_*`, `APP_STORAGE_S3_*` | Only when the report database, Active Directory or S3 storage is used |

### Switches that are off

Leave each one off unless it is needed.

| Variable | Opens |
|---|---|
| `REGISTRATION_ENABLED` | `/register`, `/account/access` |
| `PUBLIC_CHAT_ENABLED` | Chatbots without sign-in |
| `EXTERNAL_RAG_API_ENABLED` | `/api/v1/external` for other systems, and new API keys |
| `REPORT_DB_ENABLED` | Answers from the report database |
| `AD_ENABLED` | Sign-in with Active Directory |
| `RAG_CLAMD_ENABLED` | Virus scan of uploaded files |
| `LOG_CHAT_DETAILS` | Questions and passages in the log. Never in production |

### Example

```properties
DB_URL=jdbc:postgresql://private-chatbot-db:5432/chatbot_db
DB_USERNAME=postgres
DB_PASSWORD=<random hex value>
AI_BASE_URL=http://10.0.0.5:8000/v1
AI_API_KEY=<key of the model server>
AI_CHAT_MODEL=<model name>
AI_CONTEXT_TOKENS=32768
AI_EMBEDDING_PROVIDER=OLLAMA
AI_EMBEDDING_BASE_URL=http://10.0.0.5:11434
AI_EMBEDDING_MODEL=bge-m3
PGVECTOR_DIMENSIONS=1024
APP_MODEL_KEY_ENCRYPTION_KEY=<random Base64 value>
APP_OTP_ENCRYPTION_KEY=<another random Base64 value>
SESSION_COOKIE_SECURE=true
LLM_ALLOWED_HOSTS=10.0.0.5
```

## 4. Linux bind-mount volume permissions (`chown` & `chmod`)

Both Docker application images (`private-chatbot:1.0.0` and `private-chatbot-tika:1.0.0`) run as non-root user **`appuser` (UID `10001`, GID `10001`)**. When mounting host folders on Linux, prepare ownership and permissions before starting Docker Compose:

```bash
# Application logs and uploaded RAG/attachment files (UID/GID 10001)
mkdir -p ProdLogs/ArchiveLog data
sudo chown -R 10001:10001 ProdLogs data
sudo chmod 750 ProdLogs data

# Optional Active Directory / LDAPS PKCS12 truststore (read-only mount)
sudo chown 10001:10001 /path/to/ad-truststore.p12
sudo chmod 600 /path/to/ad-truststore.p12

# Optional Nginx TLS certificate directory (when using deploy/docker/nginx)
mkdir -p deploy/docker/nginx/certs
sudo chown -R root:root deploy/docker/nginx/certs
sudo chmod 755 deploy/docker/nginx/certs
sudo chmod 644 deploy/docker/nginx/certs/fullchain.pem
sudo chmod 600 deploy/docker/nginx/certs/privkey.pem

# Only if replacing PostgreSQL named volume with a Linux host bind-mount (/srv/pgdata:/var/lib/postgresql)
sudo mkdir -p /srv/pgdata
sudo chown -R 999:999 /srv/pgdata
sudo chmod 700 /srv/pgdata
```

On SELinux-enforcing distributions (RHEL, Rocky, Alma, CentOS), also run `sudo chcon -Rt svirt_sandbox_file_t ProdLogs data` (or add `:Z` to the bind-mount volume lines in Compose).

## 5. Default passwords and open ports

The application does not change or refuse these defaults. Change them before the server is reachable by users.

- **`admin` / `admin123`:** created at the first start. Sign in and change it at `/account/password`. The account is created again if it is deleted, so keep it and disable it instead, after another administrator exists.
- **Database `postgres` / `postgres`:** `POSTGRES_PASSWORD` in `deploy/docker/db/.env` works only when the database volume is created. For an existing database change it inside PostgreSQL, then set `DB_PASSWORD` to the same value:

  ```bash
  docker exec -it private-chatbot-db psql -U postgres -c "\password postgres"
  ```

- **Port 5432 (database):** the database stack publishes it on every network interface. If only the application needs it, set `POSTGRES_PORT=127.0.0.1:5432` in `deploy/docker/db/.env`.
- **Port 8081 (application):** plain HTTP on every interface. Use the Nginx stack together with `compose.behind-nginx.yml`, which removes this port.

## 6. Reverse proxy

The limits for public chatbots and registration count requests per IP address, so the application must see the real address. It accepts `X-Forwarded-For` from private addresses such as `10.x`, `172.16.x` and `192.168.x`.

- The Nginx configuration of this project overwrites the header with the real address. Keep that rule in your own proxy.
- If users can also reach port 8081 directly from a private network, they can send a false address. Close the port, or accept only the proxy. This setting is a regular expression, and there is one backslash in an environment variable:

  ```bash
  SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES=10\.0\.0\.7
  ```

## 7. Self-registration

A person asks for access to one chatbot, a manager of that chatbot decides, and the person signs in with a code sent to the mobile phone. All of these are needed for the public form:

1. `REGISTRATION_ENABLED=true`, then a restart.
2. A working OTP webhook on `/admin/settings`, with sign-in by mobile phone switched on. Without it only signed-in users can send requests, at `/account/access`.
3. On `/admin/chatbots`, a chatbot with requests switched on. Enter its managers there as well, one username or mobile number per line. Without a manager only full administrators can decide.
4. Optional: categories on `/admin/documents/categories`, and at least one category for each document that limited persons may use. Single documents can also be chosen for each person.

The manager opens `/admin/access` and chooses all documents, or some categories and single documents. An approved person without an account gets one with the mobile number as username and without a usable password. A person with an account keeps the usual way to sign in.

| Variable | Default | Meaning |
|---|---|---|
| `REGISTRATION_ENABLED` | `false` | Turns the pages on. When `false` they answer 404 and existing access keeps working |
| `REGISTRATION_REQUESTS_PER_HOUR` | `10` | Requests from one IP address. Raise it if many people share one address |
| `REGISTRATION_MAX_PENDING` | `500` | No new request is accepted while this many wait |

The number is not verified when the request is sent. The first code proves that the person owns it, so check the name before approving.

## 8. Start and update

1. Make a backup with [`deploy/backup`](backup/README.md) before every update, and test a restore once.
2. Start the database, Tika and the application. The database migrations run automatically.
3. Read `app.log`. It must contain no `ERROR` and no warning about the built-in model key.
4. Sign in, change the password of `admin`, ask a question, upload a PDF and wait until it is ready, then ask about its content.
5. Restart the application once and repeat the question.

**Update from a version before December 2026:**

- Migrations V12 to V18 run at the first start. V14 rewrites the table of passages and builds its indexes again, which takes some minutes for every 10,000 passages. Do not stop the application during this time.
- **`/api/v1/external` is now off.** If n8n or another system uses it, set `EXTERNAL_RAG_API_ENABLED=true`.
- A chatbot with its own server address no longer sends the global `AI_API_KEY` to it. Enter a key in that chatbot if its server needs one.
- `ADMIN_MANAGE_USERS` no longer allows changing administrators or giving permissions that the person does not have. Groups are managed only by full administrators.
- Department managers can no longer change or delete documents that are open to every chatbot.
- The log level is now `INFO`. Set `APP_LOG_LEVEL=DEBUG` to search for a problem.

## 9. Known limits

- **Run one instance.** Sessions, sign-in locks, request limits and running answers are kept in memory. A second instance would give each user several times the limits and would lose sessions. A restart signs everybody out.
- **No metrics or health endpoint.** For monitoring, request `/login` and expect status 200. It uses the database.
- **Files are extracted one after another.** One large scan delays the files behind it. A chat file has priority over bulk uploads, and the chat waits up to 45 seconds for it.
- **Token limits are checked before an answer.** Answers that run at the same time can therefore go slightly over the limit.
