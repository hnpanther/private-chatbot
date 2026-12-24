# syntax=docker/dockerfile:1
# =============================================================================
# Private Chatbot + Embedded Private Apache Tika 4.1 (All-in-One Dockerfile)
#
# Runs Spring Boot (Java 25) and both Apache Tika 4.1 extraction lanes
# (tika-text on 127.0.0.1:9998 and tika-ocr with Persian/English Tesseract on
# 127.0.0.1:9999) inside a single container. Tika binds strictly to loopback
# (127.0.0.1) and is never exposed outside the container.
#
# Build workflows from the repository root (no `cd` required):
#
# 1) Pre-built JAR workflow (after `./mvnw clean package -DskipTests`):
#      docker build --target prebuilt -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:latest .
#
# 2) Full multi-stage source build inside Docker (default target):
#      docker build -f deploy/docker/app-tika/Dockerfile -t private-chatbot-tika:latest .
# =============================================================================

ARG BUILD_IMAGE=eclipse-temurin:25-jdk-noble
ARG RUNTIME_IMAGE=eclipse-temurin:25-jre-noble
ARG TIKA_BASE_IMAGE=apache/tika:4.1.0-1-full

# ── Extract Java 25 JRE for Spring Boot ──────────────────────────────────────
FROM ${RUNTIME_IMAGE} AS jre25

# ── Shared All-in-One Base (Apache Tika 4.1 + Persian OCR + Java 25 JRE) ────
FROM ${TIKA_BASE_IMAGE} AS runtime-base

ARG APP_UID=10001
ARG APP_GID=10001
ARG JPEG2000_VERSION=1.4.0
ARG JPEG2000_SHA256=07fb6e3a3040122b846c5e52520033175c3251e2ec8830df82f87cb21f388bb1

USER root

# Install Persian Tesseract language data (fas) and curl for container health checks
RUN apt-get update \
    && apt-get install --yes --no-install-recommends tesseract-ocr-fas curl \
    && rm -rf /var/lib/apt/lists/* \
    && tesseract --list-langs 2>&1 | grep -qx fas \
    && tesseract --list-langs 2>&1 | grep -qx eng

# Install SHA-256 verified jai-imageio-jpeg2000 for JPXDecode scanned Persian PDFs
RUN install --directory --mode=755 /tika-extras
ADD https://repo1.maven.org/maven2/com/github/jai-imageio/jai-imageio-jpeg2000/${JPEG2000_VERSION}/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar \
    /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar
RUN echo "${JPEG2000_SHA256}  /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar" | sha256sum --check --strict - \
    && chmod 644 /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar

# Bundle Java 25 JRE for the Spring Boot application alongside Tika's own JVM
COPY --from=jre25 /opt/java/openjdk /opt/java25

ENV TZ=Asia/Tehran \
    SERVER_PORT=8081 \
    LOG_PATH=/app/ProdLogs \
    JAVA_OPTS="-XX:MaxRAMPercentage=50.0 -Dfile.encoding=UTF-8" \
    TIKA_ENABLED=true \
    TIKA_OCR_ENABLED=true \
    TIKA_TEXT_URL=http://127.0.0.1:9998 \
    TIKA_OCR_URL=http://127.0.0.1:9999 \
    TIKA_TEXT_JAVA_OPTS="-Xms128m -Xmx1g" \
    TIKA_OCR_JAVA_OPTS="-Xms128m -Xmx2g" \
    TIKA_OMP_THREAD_LIMIT=1

WORKDIR /app

# Create dedicated non-root account and directories for logs, data, and loopback Tika configs
RUN groupadd --gid ${APP_GID} appgroup \
    && useradd --uid ${APP_UID} --gid ${APP_GID} --no-create-home --shell /usr/sbin/nologin appuser \
    && mkdir -p /app/ProdLogs/ArchiveLog /app/data /app/tika-config \
    && chown -R appuser:appgroup /app

COPY --chown=appuser:appgroup deploy/docker/app-tika/config/text.json /app/tika-config/text.json
COPY --chown=appuser:appgroup deploy/docker/app-tika/config/ocr.json /app/tika-config/ocr.json
COPY --chown=appuser:appgroup deploy/docker/app-tika/entrypoint.sh /app/entrypoint.sh
RUN sed -i 's/\r$//' /app/entrypoint.sh && chmod 755 /app/entrypoint.sh \
    && find / /opt -maxdepth 3 -name 'tika-server-standard*.jar' | grep -q .

# Expose ONLY the Spring Boot web application port — never expose internal Tika ports (9998/9999)
EXPOSE 8081

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS http://127.0.0.1:${SERVER_PORT}/login > /dev/null || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]

# ── Target 1 (`--target prebuilt`): Package Locally Built target/*.jar ───────
FROM ${RUNTIME_IMAGE} AS prebuilt-extractor

WORKDIR /workspace
COPY target/*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM runtime-base AS prebuilt

COPY --from=prebuilt-extractor --chown=appuser:appgroup /workspace/extracted/dependencies/ ./
COPY --from=prebuilt-extractor --chown=appuser:appgroup /workspace/extracted/spring-boot-loader/ ./
COPY --from=prebuilt-extractor --chown=appuser:appgroup /workspace/extracted/snapshot-dependencies/ ./
COPY --from=prebuilt-extractor --chown=appuser:appgroup /workspace/extracted/application/ ./

USER appuser

# ── Target 2 (Default): Full Multi-Stage Maven Build Inside Docker ───────────
FROM ${BUILD_IMAGE} AS builder

WORKDIR /workspace

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw \
    && ./mvnw dependency:go-offline -B

COPY src/ ./src/
RUN ./mvnw clean package -DskipTests -B \
    && java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination extracted

FROM runtime-base AS runtime

COPY --from=builder --chown=appuser:appgroup /workspace/extracted/dependencies/ ./
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/application/ ./

USER appuser
