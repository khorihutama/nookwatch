# Deploying Nookwatch

Nookwatch runs as a single static Go binary serving both the signaling API and
the viewer PWA. It stores pairing hashes, device metadata, and the append-only
audit log in a single SQLite file and never relays video or audio.

Because the server speaks plain HTTP internally, always place it behind a TLS
terminator (Caddy, Nginx, or Cloudflare Tunnel) before exposing it outside
loopback.

## 1. Docker Compose quickstart (recommended)

The provided [Dockerfile](../Dockerfile) builds the PWA with pnpm and compiles
a static Linux binary into `gcr.io/distroless/static-debian12:nonroot` with no
shell, no root user, and a built-in `/healthz` health check.

1. Create your environment file from the template:
   ```sh
   cp .env.example .env
   ```
2. Edit `.env`:
   - Set `NW_PUBLIC_URL` to your public `https://` origin (no trailing slash).
   - Generate a random enrollment token (at least 24 characters):
     ```sh
     openssl rand -hex 24
     ```
     and set it as `NW_ENROLL_TOKEN`.
   - Set `NW_CLIENT_IP_HEADER` to the single-IP header overwritten by your TLS
     proxy (`X-Real-IP` for Caddy/Nginx, or `CF-Connecting-IP` for Cloudflare
     Tunnel). Never use `X-Forwarded-For` or `Forwarded` (rejected at startup).
   - Keep `NW_TURN_PROVIDER=stun-only` if you only monitor on direct/STUN paths
     or rely on client-side BYO-TURN; otherwise configure `cloudflare`,
     `metered`, or `coturn-hmac`.
3. Build and start the container:
   ```sh
   docker compose up -d --build
   ```
4. Verify the local loopback binding and health endpoint:
   ```sh
   docker compose ps
   curl -fsS http://127.0.0.1:8080/healthz
   ```

The compose file binds `127.0.0.1:8080:8080` only, mounts a persistent volume
(`nookwatch-data`) at `/data` for SQLite WAL files, mounts the root filesystem
read-only with a small `/tmp` tmpfs, drops all Linux capabilities, and sets
`no-new-privileges:true`.

## 2. TLS reverse proxy and HSTS

Nookwatch sets `Strict-Transport-Security` only when it terminates TLS itself.
When running behind a proxy or tunnel, configure HSTS at the TLS edge:

### Caddy
Use [deploy/Caddyfile](../deploy/Caddyfile) as a starting point:
- Automatic Let's Encrypt certificates for your domain.
- `Strict-Transport-Security "max-age=31536000; includeSubDomains"`.
- `header_up X-Real-IP {remote_host}` paired with `NW_CLIENT_IP_HEADER=X-Real-IP`.

### Nginx
Use [deploy/nginx.conf](../deploy/nginx.conf) as a starting point:
- Redirects port 80 to 443 with TLS 1.2/1.3 and HSTS (`always`).
- Sets `X-Real-IP $remote_addr` paired with `NW_CLIENT_IP_HEADER=X-Real-IP`.
- Upgrades WebSocket connections on `/api/v1/ws` with `proxy_buffering off` and
  `proxy_read_timeout 120s` (above the server's 75 s idle timeout).

### Cloudflare Tunnel (`cloudflared`)
1. Point your tunnel hostname (`https://nook.example.com`) to
   `http://127.0.0.1:8080`.
2. In `.env`, set `NW_PUBLIC_URL=https://nook.example.com` and
   `NW_CLIENT_IP_HEADER=CF-Connecting-IP`.
3. Enable **HTTP Strict Transport Security (HSTS)** in Cloudflare SSL/TLS Edge
   Certificates (`max-age=31536000`, `includeSubDomains`).

## 3. Separate static hosting for the viewer PWA (optional)

If you prefer hosting `web/dist` on Cloudflare Pages, Cloudflare Workers static
assets, or another CDN while running the signaling server on a separate host:

1. Build the PWA:
   ```sh
   cd web
   pnpm install --frozen-lockfile
   pnpm run build
   ```
2. Publish `web/dist`. Vite copies [web/public/_headers](../web/public/_headers)
   into `web/dist/_headers`, preserving the strict Content Security Policy,
   `X-Content-Type-Options`, `Referrer-Policy`, `X-Frame-Options`,
   `Cross-Origin-Opener-Policy`, `Permissions-Policy`, HSTS, and cache rules.
3. On the signaling server, add the PWA's origin to `NW_ALLOWED_ORIGINS` (for
   example `NW_ALLOWED_ORIGINS=https://watch.example.com`).

## 4. TURN / ICE options

- **`stun-only` (default):** zero third-party keys; works on same Wi-Fi and
  open NATs.
- **`cloudflare` / `metered` / `coturn-hmac`:** configure credentials only via
  `.env` or your host secret manager (never commit `.env`).
- **Client BYO-TURN:** viewers and the Android camera app can enter their own
  `turn:`/`turns:` server locally in **Jaringan**; those credentials never leave
  the device.

## 5. Secret rotation and SQLite backup

### Rotating `NW_ENROLL_TOKEN`
Generate a new 24+ character token, update `.env`, and restart the container
(`docker compose up -d`). Existing paired cameras and viewers keep working; only
new camera registrations require the new token.

### Rotating TURN provider keys
Rotate the key at your TURN provider, update `.env`, and restart. If you need to
revoke a key immediately before issuing a replacement, temporarily set
`NW_TURN_PROVIDER=stun-only` and restart; local Wi-Fi viewing continues to work.

### Backing up SQLite safely (WAL mode)
Do not copy `nookwatch.db` blindly while the server is writing without its WAL
files. Stop the container briefly or take an online backup from a host that has
`sqlite3`:

```sh
# Safe offline copy from the Docker volume
docker compose stop nookwatch
docker run --rm -v nookwatch_nookwatch-data:/data -v "$PWD:/backup" \
  alpine:3.21 tar czf /backup/nookwatch-data-$(date +%F).tar.gz -C /data .
docker compose start nookwatch
```

Keep backups restricted (`chmod 600`): the database stores only SHA-256 token
hashes, not raw tokens, plus device names and audit events.

## 6. Post-deploy verification checklist

1. `curl -fsS https://nook.example.com/healthz` returns `{"service":"nookwatch","status":"ok"}`.
2. `curl -sI https://nook.example.com/` includes `Content-Security-Policy`,
   `Strict-Transport-Security`, `X-Content-Type-Options: nosniff`,
   `Referrer-Policy: no-referrer`, and `X-Frame-Options: DENY`.
3. `POST /api/v1/cameras` without `X-Nookwatch-Enroll` returns `401`.
4. A browser request with a foreign `Origin` to `/api/v1/me` returns `403`.
5. Register the Android camera app, open a QR pairing, pair a viewer PWA,
   confirm **Mulai Pantau** opens video/audio, and confirm **Berhenti Pantau**
   and **Cabut semua sesi** immediately stop the camera and close the session.
