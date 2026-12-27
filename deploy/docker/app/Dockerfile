# syntax=docker/dockerfile:1
# =============================================================================
# Private Chatbot — Production Dockerfile (Java 25 / Spring Boot 4.2)
#
# Supports two build workflows from the repository root:
#
# 1) Pre-built JAR workflow (fastest & 100% offline inside Docker):
#      ./mvnw clean package -DskipTests
#      docker build --target prebuilt -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .
#
# 2) Full multi-stage source build inside Docker (default target):
#      docker build -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .
#
# Air-gapped / internal registry override example:
#      docker build --target prebuilt \
#        --build-arg RUNTIME_IMAGE=registry.local/eclipse-temurin:25-jre-noble \
#        -f deploy/docker/app/Dockerfile -t private-chatbot:1.0.0 .
# =============================================================================

ARG BUILD_IMAGE=eclipse-temurin:25-jdk-noble
ARG RUNTIME_IMAGE=eclipse-temurin:25-jre-noble

# ── Shared Minimal Non-Root JRE Base ─────────────────────────────────────────
FROM ${RUNTIME_IMAGE} AS runtime-base

ARG APP_UID=10001
ARG APP_GID=10001

ENV TZ=Asia/Tehran \
    SERVER_PORT=8081 \
    LOG_PATH=/app/ProdLogs \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -Dfile.encoding=UTF-8"

WORKDIR /app

# Create dedicated non-root system account and writable log/data directories
RUN groupadd --gid ${APP_GID} appgroup \
    && useradd --uid ${APP_UID} --gid ${APP_GID} --no-create-home --shell /usr/sbin/nologin appuser \
    && mkdir -p /app/ProdLogs/ArchiveLog /app/data \
    && chown -R appuser:appgroup /app

EXPOSE 8081

# Probe the public login endpoint to verify Spring MVC readiness
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -fsS http://127.0.0.1:${SERVER_PORT}/login > /dev/null || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} org.springframework.boot.loader.launch.JarLauncher"]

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

# Copy Maven Wrapper and POM first to maximize Docker layer caching for dependencies
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./

# Normalize potential Windows CRLF line endings on mvnw before executing in Linux
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw \
    && ./mvnw dependency:go-offline -B

# Copy application source code and package the executable Spring Boot JAR
COPY src/ ./src/
RUN ./mvnw clean package -DskipTests -B \
    && java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination extracted

FROM runtime-base AS runtime

# Copy Spring Boot layers ordered from least-frequently to most-frequently changing
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/dependencies/ ./
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder --chown=appuser:appgroup /workspace/extracted/application/ ./

USER appuser
