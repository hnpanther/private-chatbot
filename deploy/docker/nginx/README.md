# Nginx HTTPS Reverse Proxy (`deploy/docker/nginx`)

Hardened, offline-ready **Nginx** reverse proxy stack providing TLS 1.2/1.3 termination, HTTP→HTTPS redirection, real-time SSE token streaming (`proxy_buffering off`), large RAG/attachment uploads, and strict network isolation so the Spring Boot application is reachable **only** through Nginx.

## Network Isolation & Architecture

```text
Client Browser (HTTPS :443 / HTTP :80 -> 301 HTTPS)
        │
        ▼
┌──────────────────────────────┐
│   private-chatbot-nginx      │  Published host ports: 80, 443 ONLY
│   (read-only, cap_drop ALL)  │  Network: private-chatbot-proxy-net ONLY
└──────────────┬───────────────┘
               │  http://private-chatbot-app-tika:8081  (or private-chatbot-app:8081)
               ▼
┌──────────────────────────────┐
│  Spring Boot Application     │  Published host ports: NONE (ports: !reset [])
│  (SESSION_COOKIE_SECURE=true)│  Networks: private-chatbot-proxy-net + private-chatbot-net
└──────────────┬───────────────┘
               │
               ▼
┌──────────────────────────────┐
│  PostgreSQL 18.7 + pgVector  │  Network: private-chatbot-net ONLY
└──────────────────────────────┘
```

- **Zero direct access to Spring Boot:** Using `compose.behind-nginx.yml` removes `ports:` (`ports: !reset []`) from the Spring Boot container so port `8081` is never published on the host or LAN.
- **Database isolation:** Nginx joins **only** `private-chatbot-proxy-net` and cannot connect to PostgreSQL (`private-chatbot-net`) or standalone Tika (`private-chatbot-tika-net`).
- **No duplicate security headers:** Spring Security already emits strict per-route `Content-Security-Policy` (including the stricter sandbox policy on `/js/diagram-frame.html`), `X-Frame-Options`, `X-Content-Type-Options`, `Referrer-Policy`, and `Permissions-Policy`. Nginx adds only transport-layer `Strict-Transport-Security` (HSTS) and disables `server_tokens`.
- **100% offline-safe TLS:** OCSP stapling is intentionally disabled so Nginx never attempts outbound internet lookups in air-gapped networks.

## Required Configuration Checklist

When placing Private Chatbot behind Nginx HTTPS, configure these settings:

| Component | File | Required Setting | Why |
|---|---|---|---|
| **Nginx** | `deploy/docker/nginx/certs/` | `fullchain.pem` & `privkey.pem` | TLS certificate chain and private key (mounted read-only) |
| **Nginx** | `deploy/docker/nginx/.env` | `UPSTREAM_HOST` | Set to `private-chatbot-app-tika` (for `app-tika`) or `private-chatbot-app` (for `app`) |
| **Nginx** | `deploy/docker/nginx/.env` | `NGINX_SERVER_NAME` | Your domain (e.g. `chat.company.local`) or `_` catch-all |
| **Nginx** | `deploy/docker/nginx/.env` | `CLIENT_MAX_BODY_SIZE=60m` | Must be `>=` Spring Boot `UPLOAD_MAX_REQUEST_SIZE` (`55MB`) |
| **Spring Boot** | `compose.behind-nginx.yml` | `ports: !reset []` + `expose: ["8081"]` | Unpublishes port `8081` on the host so Nginx is the sole entry point |
| **Spring Boot** | `compose.behind-nginx.yml` (or `.env`) | `SESSION_COOKIE_SECURE=true` | Marks `JSESSIONID` cookie `Secure` so browsers transmit it only over HTTPS |
| **Spring Boot** | `application.properties` *(pre-configured)* | `server.forward-headers-strategy=native` | Makes Tomcat honour `X-Forwarded-Proto`, `X-Forwarded-Host`, and `X-Forwarded-For` from the private Docker network |

## Step 1 — Prepare TLS Certificates

Place your enterprise CA-signed certificate chain and private key in `deploy/docker/nginx/certs/` (git-ignored):

- `deploy/docker/nginx/certs/fullchain.pem`
- `deploy/docker/nginx/certs/privkey.pem`

For local or internal lab testing, you can generate an offline self-signed certificate with OpenSSL:

```bash
openssl req -x509 -nodes -newkey rsa:2048 -days 365 \
  -keyout deploy/docker/nginx/certs/privkey.pem \
  -out deploy/docker/nginx/certs/fullchain.pem \
  -subj "/CN=chat.company.local" \
  -addext "subjectAltName=DNS:chat.company.local,DNS:localhost,IP:127.0.0.1"
```

## Step 2 — Start Nginx & Spring Boot in Internal-Only Mode (From Repository Root)

Run every command from the **repository root** (`private-chatbot/` — no `cd` required):

```bash
# 1. Configure Nginx environment
cp deploy/docker/nginx/.env.example deploy/docker/nginx/.env
# Edit deploy/docker/nginx/.env (set NGINX_SERVER_NAME and UPSTREAM_HOST)

# 2. Start Nginx first (creates private-chatbot-proxy-net)
docker compose -f deploy/docker/nginx/docker-compose.yml \
  --env-file deploy/docker/nginx/.env up -d

# 3A. Start All-in-One App + Internal Tika locked down behind Nginx (NO host port 8081):
docker compose -f deploy/docker/app-tika/docker-compose.yml \
  -f deploy/docker/app-tika/compose.behind-nginx.yml \
  --env-file deploy/docker/app-tika/.env up -d --no-build

# OR 3B. Start Separate App stack locked down behind Nginx (NO host port 8081):
docker compose -f deploy/docker/app/docker-compose.yml \
  -f deploy/docker/app/compose.behind-nginx.yml \
  --env-file deploy/docker/app/.env up -d --no-build
```

*(Alternative without the overlay file: remove/comment out the `ports:` section in `deploy/docker/app/docker-compose.yml` or `deploy/docker/app-tika/docker-compose.yml`, attach the service to `private-chatbot-proxy-net`, and set `SESSION_COOKIE_SECURE=true` in `.env`.)*

## Step 3 — Verify Lockdown, HTTPS & Proxy Headers

```bash
# 1. Confirm Spring Boot publishes ZERO host ports (output must be empty)
docker port private-chatbot-app-tika

# 2. Confirm Nginx publishes ONLY ports 80 and 443
docker port private-chatbot-nginx

# 3. Validate rendered Nginx config syntax inside the container
docker exec private-chatbot-nginx nginx -t

# 4. Verify HTTP -> HTTPS 301 redirect
curl -I http://localhost/login

# 5. Verify HTTPS login page, HSTS, CSP, and Secure JSESSIONID cookie
curl -k -I https://localhost/login
```

## Upstream Load Balancer Note (`X-Forwarded-For`)

By default, `conf/proxy_params.conf` sets `proxy_set_header X-Forwarded-For $remote_addr;` so clients connecting directly to Nginx **cannot spoof `X-Forwarded-For`** to bypass public chatbot per-IP rate limits. If another trusted enterprise load balancer sits in front of Nginx, add `set_real_ip_from <lb-cidr>;` and `real_ip_header X-Forwarded-For;` to `nginx.conf` so `$remote_addr` resolves to the real client IP safely.

## Air-Gapped Transfer

```bash
# On the build machine
docker pull nginx:1.27-alpine
docker save -o nginx-1.27-alpine.tar nginx:1.27-alpine

# On the air-gapped server
docker load -i nginx-1.27-alpine.tar
docker compose -f deploy/docker/nginx/docker-compose.yml \
  --env-file deploy/docker/nginx/.env up -d --no-build
```
