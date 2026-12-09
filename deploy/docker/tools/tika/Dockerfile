# =============================================================================
# Apache Tika 4.1 Custom Image with Persian OCR (fas) & JPEG 2000 PDF Support
# Mirrors file-management/deploy/tika/Dockerfile so both platforms share the
# exact same document extraction and OCR capabilities.
#
# Build & verify languages:
#   docker compose build
#   docker compose run --rm --no-deps --entrypoint tesseract tika-ocr --list-langs
# =============================================================================
ARG TIKA_VERSION=4.1.0-1
FROM apache/tika:${TIKA_VERSION}-full

USER root

# Install Persian Tesseract language data (tesseract-ocr-fas) and verify both fas and eng exist
RUN apt-get update \
    && apt-get install --yes --no-install-recommends tesseract-ocr-fas \
    && rm -rf /var/lib/apt/lists/* \
    && tesseract --list-langs 2>&1 | grep -qx fas \
    && tesseract --list-langs 2>&1 | grep -qx eng

# Install jai-imageio-jpeg2000 into /tika-extras/ (on Tika server's and forked JVMs' classpath)
# so PDFBox can decode scanned PDFs containing JPXDecode (JPEG 2000) page images.
# Pinned by strict SHA-256 checksum for supply-chain integrity.
ARG JPEG2000_VERSION=1.4.0
ARG JPEG2000_SHA256=07fb6e3a3040122b846c5e52520033175c3251e2ec8830df82f87cb21f388bb1
RUN install --directory --mode=755 /tika-extras
ADD https://repo1.maven.org/maven2/com/github/jai-imageio/jai-imageio-jpeg2000/${JPEG2000_VERSION}/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar \
    /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar
RUN echo "${JPEG2000_SHA256}  /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar" | sha256sum --check --strict - \
    && chmod 644 /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar

# Return to the official image's unprivileged user and verify read permissions
USER 35002:35002
RUN test -r /tika-extras/jai-imageio-jpeg2000-${JPEG2000_VERSION}.jar
