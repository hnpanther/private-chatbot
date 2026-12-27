# All-in-One Application + Internal Apache Tika 4.1 (`deploy/docker/app-tika`)

Single-container deployment that bundles **Private Chatbot (Spring Boot 4.2 / Java 25)** together with both **Apache Tika 4.1** extraction lanes inside one image:

- **Spring Boot Application (`0.0.0.0:8081`)**: Exposed web UI and API (the **only** port exposed by this container).
- **`tika-text` (`127.0.0.1:9998`)**: Internal loopback-only fast extraction lane for Office documents and text-layer PDFs (`OCR` disabled, `pdf-parser.sortByPosition=true`).
- **`tika-ocr` (`127.0.0.1:9999`)**: Internal loopback-only OCR lane with Tesseract (`fas+eng` Persian + English) and `jai-imageio-jpeg2000` (`1.4.0`, SHA-256 verified) for scanned PDFs and images.

Because both Tika servers bind strictly to `127.0.0.1` and neither port `9998` nor `9999` is exposed in `Dockerfile` or published in `docker-compose.yml`, **Apache Tika is completely unreachable from the host or Docker network** — only the Spring Boot application inside the container can communicate with it.

## Build Image (Directly from Repository Root — No `cd` Required)

### Option 1 — Pre-Built JAR Build (Recommended)

First package the application JAR locally, then assemble the all-in-one image with `--target prebuilt`:

```bash
# 1. Build the executable Spring Boot JAR
./mvnw clean package -DskipTests
# (On Windows PowerShell / CMD: .\mvnw.cmd clean package -DskipTests)

# 2. Build the all-in-one Docker image from the repository root
docker build --target prebuilt -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:1.0.0 .
```

### Option 2 — Full Multi-Stage Build Inside Docker

When you want Docker to run Maven compilation and packaging itself (without running `mvn package` beforehand):

```bash
docker build -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:1.0.0 .
```

### Option 3 — Using Internal / Air-Gapped Registry Mirrors

Override base images with `--build-arg`:

```bash
# With --target prebuilt
docker build --target prebuilt \
  --build-arg TIKA_BASE_IMAGE=registry.local/apache/tika:4.1.0-1-full \
  --build-arg RUNTIME_IMAGE=registry.local/library/eclipse-temurin:25-jre-noble \
  -f deploy/docker/app-tika/Dockerfile \
  -t private-chatbot-tika:1.0.0 .

# Full build inside Docker (also overrides BUILD_IMAGE)
docker build \
  --build-arg BUILD_IMAGE=registry.local/library/eclipse-temurin:25-jdk-noble \
  --build-arg RUNTIME_IMAGE=registry.local/library/eclipse-temurin:25-jre-noble \
  --build-arg TIKA_BASE_IMAGE=registry.local/apache/tika:4.1.0-1-full \
  -f deploy/docker/app-tika/Dockerfile \
  -t private-chatbot-tika:1.0.0 .
```

## Verify the Built Image

```bash
# Verify Persian (fas) and English (eng) Tesseract OCR languages
docker run --rm --entrypoint tesseract private-chatbot-tika:1.0.0 --list-langs

# Verify bundled Java 25 JRE for Spring Boot
docker run --rm --entrypoint /opt/java25/bin/java private-chatbot-tika:1.0.0 -version
```

## Linux Host Volume Permissions (`chown` & `chmod`)

This container runs strictly as non-root **`appuser` (UID `10001`, GID `10001`)**. Before starting Compose on Linux, create and own the bind-mounted directories:

```bash
mkdir -p ProdLogs/ArchiveLog data
sudo chown -R 10001:10001 ProdLogs data
sudo chmod 750 ProdLogs data
```

If mounting an optional Active Directory LDAPS truststore (`ad-truststore.p12`), set `sudo chown 10001:10001 ad-truststore.p12 && sudo chmod 600 ad-truststore.p12`. On SELinux-enforcing hosts, add `:Z` to the bind mounts or run `sudo chcon -Rt svirt_sandbox_file_t ProdLogs data`.

## Start with Docker Compose (From Repository Root)

Make sure PostgreSQL + pgVector (`deploy/docker/db/`) is already running on `private-chatbot-net`:

```bash
cp deploy/docker/app-tika/.env.example deploy/docker/app-tika/.env
# Edit deploy/docker/app-tika/.env with your database, LLM, embedding, and security values

docker compose -f deploy/docker/app-tika/docker-compose.yml --env-file deploy/docker/app-tika/.env up -d --no-build
```

Verify that only port `8081` is published externally:

```bash
docker port private-chatbot-app-tika
```

## Standalone `docker run` Example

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
  -e AI_CHAT_MODEL=your-model-name \
  -e TIKA_ENABLED=true \
  -e TIKA_OCR_ENABLED=true \
  -e TIKA_TEXT_URL=http://127.0.0.1:9998 \
  -e TIKA_OCR_URL=http://127.0.0.1:9999 \
  --add-host=host.docker.internal:host-gateway \
  private-chatbot-tika:1.0.0
```

## Export & Load for Air-Gapped Servers

```bash
# On the build machine
docker save -o private-chatbot-all-in-one.tar private-chatbot-tika:1.0.0

# On the air-gapped target server
docker load -i private-chatbot-all-in-one.tar
docker compose -f deploy/docker/app-tika/docker-compose.yml --env-file deploy/docker/app-tika/.env up -d --no-build
```

## Memory & Resource Sizing

Because one container hosts the Spring Boot JVM plus both internal Tika JVMs (`tika-text` and `tika-ocr` with forked parsing pipes), allocate at least **6 GB RAM** to the container (configurable via `JAVA_OPTS`, `TIKA_TEXT_JAVA_OPTS`, `TIKA_OCR_JAVA_OPTS`, and `TIKA_OMP_THREAD_LIMIT` in `.env`).
