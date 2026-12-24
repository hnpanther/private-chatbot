#!/bin/sh
# =============================================================================
# All-in-One Entrypoint: Private Loopback Apache Tika 4.1 + Private Chatbot App
#
# Starts internal Apache Tika lanes bound strictly to 127.0.0.1 (ports 9998 and
# 9999, never exposed outside the container), then runs the Spring Boot app on
# Java 25 and forwards SIGTERM/SIGINT cleanly to every child process.
# =============================================================================
set -eu

TIKA_TEXT_PID=""
TIKA_OCR_PID=""
APP_PID=""

cleanup() {
    if [ -n "${APP_PID}" ] && kill -0 "${APP_PID}" 2>/dev/null; then
        kill -TERM "${APP_PID}" 2>/dev/null || true
    fi
    if [ -n "${TIKA_TEXT_PID}" ] && kill -0 "${TIKA_TEXT_PID}" 2>/dev/null; then
        kill -TERM "${TIKA_TEXT_PID}" 2>/dev/null || true
    fi
    if [ -n "${TIKA_OCR_PID}" ] && kill -0 "${TIKA_OCR_PID}" 2>/dev/null; then
        kill -TERM "${TIKA_OCR_PID}" 2>/dev/null || true
    fi
    wait 2>/dev/null || true
}

trap cleanup INT TERM

start_tika_lane() {
    lane_name="$1"
    config_file="$2"
    jvm_opts="$3"
    port="$4"

    tika_jar="$(find / /opt -maxdepth 3 -name 'tika-server-standard*.jar' 2>/dev/null | head -n 1 || true)"
    if [ -z "${tika_jar}" ]; then
        echo "[entrypoint] ERROR: tika-server-standard JAR not found inside image; ${lane_name} cannot start" >&2
        return 1
    fi

    echo "[entrypoint] Starting internal ${lane_name} on 127.0.0.1:${port}..."
    # shellcheck disable=SC2086
    HOME=/tmp OMP_THREAD_LIMIT="${TIKA_OMP_THREAD_LIMIT:-1}" \
        java ${jvm_opts} -cp "${tika_jar}:/tika-extras/*" \
        org.apache.tika.server.core.TikaServerCli \
        -h 127.0.0.1 -p "${port}" -c "${config_file}" &
    eval "${5}=$!"
}

if [ "${TIKA_ENABLED:-true}" = "true" ]; then
    start_tika_lane "tika-text" "/app/tika-config/text.json" "${TIKA_TEXT_JAVA_OPTS:--Xms128m -Xmx1g}" "9998" TIKA_TEXT_PID
    if [ "${TIKA_OCR_ENABLED:-true}" = "true" ]; then
        start_tika_lane "tika-ocr" "/app/tika-config/ocr.json" "${TIKA_OCR_JAVA_OPTS:--Xms128m -Xmx2g}" "9999" TIKA_OCR_PID
    fi
fi

echo "[entrypoint] Starting Private Chatbot on port ${SERVER_PORT:-8081} (Java 25)..."
# shellcheck disable=SC2086
/opt/java25/bin/java ${JAVA_OPTS:-"-XX:MaxRAMPercentage=50.0 -Dfile.encoding=UTF-8"} \
    org.springframework.boot.loader.launch.JarLauncher &
APP_PID="$!"

# Wait for the primary application process; propagate its exit code and clean up Tika lanes
set +e
wait "${APP_PID}"
EXIT_CODE=$?
set -e
cleanup
exit "${EXIT_CODE}"
