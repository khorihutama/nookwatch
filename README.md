# Nookwatch

Nookwatch turns a spare Android phone into a room camera and lets up to two
other devices watch it live from a browser. Video and audio travel directly
between the phones over WebRTC with DTLS-SRTP encryption. The server only
introduces the devices to each other; it never sees or stores media.

Nookwatch is a general monitoring tool. It is not a medical device and does not
replace direct supervision.

## What is in this repository

| Folder | Contents |
| --- | --- |
| `server/` | Go signaling server with SQLite: pairing, device tokens, WebSocket signaling, rate limits, append-only audit log, TURN credential providers |
| `web/` | Viewer PWA (React, TypeScript, Vite): pairing, live view, sessions and audit, network settings |
| `docs/` | `protocol.md` (REST, WebSocket and audit contract) and `threat-model.md` |

The Android camera app is not in this repository yet. A camera simulator under
`web/e2e/harness/` plays its role in the end-to-end tests.

## How it works

1. The camera phone registers with the server and opens a pairing. It shows a
   QR code and a 6-digit code that work once and expire after two minutes.
2. A viewer scans the QR code or types the code and gives itself a name. The
   server returns a device token for that room.
3. The camera stays off until a viewer presses **Mulai Pantau**. The server
   tells the camera to start, the camera sends a WebRTC offer, and the media
   path opens directly (same Wi-Fi), through STUN, or through a TURN relay.
4. When the last viewer presses **Berhenti Pantau**, leaves, or is revoked,
   the server tells the camera to turn the camera and microphone off.

At most two viewers watch at once. Any paired device can see the device list
and audit log of its room and revoke viewer access.

## Run the server

Requires Go 1.26.12 or newer.

```sh
cd server
go build -o nookwatch ./cmd/nookwatch
NW_ENROLL_TOKEN="$(openssl rand -hex 24)" \
NW_STATIC_DIR=../web/dist \
./nookwatch
```

The server listens on `127.0.0.1:8080` by default and serves the PWA build
when `NW_STATIC_DIR` is set. In production, put it behind a TLS terminator and
set `NW_PUBLIC_URL` to the public `https://` origin. All settings are listed in
[docs/protocol.md](docs/protocol.md#server-configuration). The server refuses
to start with an invalid or incomplete configuration.

### TURN

`NW_TURN_PROVIDER` selects where relay credentials come from:

| Provider | Settings |
| --- | --- |
| `stun-only` (default) | `NW_STUN_URLS` |
| `cloudflare` | `NW_CF_TURN_KEY_ID`, `NW_CF_TURN_KEY_TOKEN` |
| `metered` | `NW_METERED_APP`, `NW_METERED_API_KEY` |
| `coturn-hmac` | `NW_COTURN_URLS`, `NW_COTURN_SECRET` |

Viewers can also add their own TURN server in the **Jaringan** tab. Those
credentials stay in that browser and are never sent to the server.

## Run the viewer PWA

Requires Node.js 22 or newer and pnpm.

```sh
cd web
pnpm install
pnpm dev        # http://localhost:5173, proxies /api to 127.0.0.1:8080
pnpm build      # writes web/dist for the Go server to serve
```

## Tests

```sh
# server
cd server
go vet ./...
go test -race -count=1 ./...

# viewer
cd web
pnpm typecheck
pnpm test
pnpm build
pnpm e2e        # builds and starts the Go server, then runs Playwright
```

On Windows, run the Go commands inside WSL. `pnpm e2e` starts the Go server
through WSL automatically; point `NW_E2E_GO_BIN` at the Go binary inside WSL
if `go` is not on its `PATH`. The end-to-end tests use Chrome with a fake
camera and microphone.

## Security

- Pairing codes are single use, expire quickly and are rate limited per IP.
- Device tokens are random 256-bit secrets; the server stores only hashes.
- Every WebSocket message is checked against the sender's role, room and
  session before it is relayed.
- Revoking a device invalidates its token and closes its live session at once.
- Logs and the audit trail never contain tokens, pairing secrets or TURN
  credentials.

See [docs/threat-model.md](docs/threat-model.md) for the full threat model,
residual risks and rollback steps.
