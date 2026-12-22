# Apache Tika 4.1 (Text & Persian/English OCR)

Two-lane Apache Tika 4.1 document extraction stack matching the `file-management` platform architecture, prepared for offline RAG document ingestion and text/OCR extraction:

- **`tika-text` (`127.0.0.1:9998`)**: Fast extraction for Word, Excel, PowerPoint, OpenDocument, RTF, and text-layer PDFs (`OCR` disabled).
- **`tika-ocr` (`127.0.0.1:9999`)**: Page-by-page Tesseract OCR (`fas+eng` Persian + English) plus `jai-imageio-jpeg2000` for scanned PDFs containing `JPXDecode` images.

## Build & Start (Directly from Repository Root — No `cd` Required)

```bash
# 1. Build the custom Apache Tika image (Persian OCR + JPEG 2000 support)
docker build -f deploy/docker/tools/tika/Dockerfile -t private-chatbot/tika:4.1.0-1-fas deploy/docker/tools/tika

# 2. Verify Persian (fas) and English (eng) OCR languages
docker run --rm --entrypoint tesseract private-chatbot/tika:4.1.0-1-fas --list-langs

# 3. Copy environment template and start both lanes (tika-text & tika-ocr)
cp deploy/docker/tools/tika/.env.example deploy/docker/tools/tika/.env
docker compose -f deploy/docker/tools/tika/docker-compose.yml --env-file deploy/docker/tools/tika/.env up -d --no-build
```

> **Tip:** If you already built `file-management/tika:4.1.0-1-fas` on this machine, you can set `TIKA_IMAGE=file-management/tika:4.1.0-1-fas` in `.env` and start immediately with `docker compose up -d --no-build`.

### Air-Gapped Transfer

```bash
# Export on build machine
docker save private-chatbot/tika:4.1.0-1-fas -o tika-4.1.0-1-fas.tar

# Load on air-gapped server
docker load -i tika-4.1.0-1-fas.tar
docker compose up -d --no-build
```

## Verify & Test Endpoints

```bash
curl.exe http://127.0.0.1:9998/version
curl.exe http://127.0.0.1:9999/version

# Extract plain text from Office / text PDF
curl.exe -T document.docx http://127.0.0.1:9998/tika/text

# Extract Persian/English text from image or scanned PDF
curl.exe -T scanned.pdf   http://127.0.0.1:9999/tika/text

# OCR presets on tika-ocr
curl.exe -T mixed.pdf     http://127.0.0.1:9999/tika/preset/every-page/text
curl.exe -T mixed.pdf     http://127.0.0.1:9999/tika/preset/text-layer-only/text
curl.exe -T scanned.pdf   http://127.0.0.1:9999/tika/preset/ocr-only/text
```

## Persian PDF Reading Order

Both lanes set `pdf-parser.sortByPosition=true` under `parse-context`. Many Persian PDFs store right-to-left runs out of reading order. Without this option the words of a line are joined in the wrong order, clause headings are not recognized and retrieval quality drops. After changing `config/*.json`, restart both containers and re-index existing documents from `/admin/documents`. Pages laid out in several columns are read line by line across the columns, so check such files after indexing.

The application container reaches both lanes at port `9998` through `private-chatbot-tika-net`. Port `9999` exists only on the host.

## Security Hardening

- **Loopback Binding (`127.0.0.1`):** `tika-server` has no built-in authentication; keep ports bound to `127.0.0.1` (or firewall-restricted to the application host only).
- **Sandboxed Containers:** Both containers run as non-root (`35002:35002`) with `read_only: true`, `cap_drop: [ALL]`, `no-new-privileges:true`, isolated `/tmp` volumes, forked parsing JVMs (`pipes`), and an isolated bridge network (`private-chatbot-tika-net`).
