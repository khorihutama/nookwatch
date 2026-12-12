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
| `web/` | Viewer PWA (React, TypeScript, Vite): pairing, live view, sessions and audit, network settings, static hosting `_headers` |
| `android/` | Camera app (Kotlin, Android 8.0 / API 26 and newer, targets API 35): standalone LAN host or remote registration, QR pairing, on-demand WebRTC camera, foreground service, network and thermal settings |
| `deploy/` | Example TLS reverse proxy configurations (`Caddyfile`, `nginx.conf`) |
| `docs/` | `protocol.md` (REST, WebSocket and audit contract), `threat-model.md`, and `deploy.md` |

A camera simulator under `web/e2e/harness/` plays the camera's role in the
browser end-to-end tests.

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

### Deploy with Docker

A production [Dockerfile](Dockerfile), [docker-compose.yml](docker-compose.yml)
(default `NW_TURN_PROVIDER=stun-only`, persistent SQLite volume, read-only root
filesystem, loopback port binding), [.env.example](.env.example), and reverse
proxy examples (`deploy/Caddyfile`, `deploy/nginx.conf`) are included:

```sh
cp .env.example .env
# edit .env: set NW_PUBLIC_URL and NW_ENROLL_TOKEN (24+ random chars)
docker compose up -d --build
```

See [docs/deploy.md](docs/deploy.md) for TLS/HSTS proxy setup, separate static
PWA hosting (`web/public/_headers`), secret rotation, and SQLite backup steps.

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

## Build the camera app

Requires JDK 17 or newer (21 recommended) and the Android SDK. The Gradle
wrapper downloads Gradle 9.6.1 (checksum pinned) and the Android Gradle plugin
installs the missing SDK packages when their licenses are accepted.

```sh
cd android
./gradlew :app:assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest  # JVM unit tests, no phone needed
./gradlew :app:lintDebug          # lint errors fail the build
```

On Windows use `gradlew.bat` with `JAVA_HOME` and `ANDROID_HOME` set.

### Using the camera app

1. Open the app on the spare phone, enter the server URL (`https://` or
   `wss://`), a room name, a camera name and, if the server sets
   `NW_ENROLL_TOKEN`, the enrollment token. The app registers with
   `POST /api/v1/cameras` and keeps the device token encrypted with a key from
   the Android Keystore.
2. Allow camera, microphone and notifications. The app runs a foreground
   service with a permanent notification that says whether the camera is in
   standby or being watched, and how many viewers are connected.
3. Tap **Tampilkan QR pairing** and scan the QR code from the viewer PWA, or
   type the 6-digit code. The dialog counts down and offers **Buat kode baru**
   when the code expires.
4. In standby the camera, microphone and video encoder are off; only the
   outbound WebSocket to the server stays open. When a paired viewer presses
   **Mulai Pantau**, the app opens the camera and sends one WebRTC offer per
   viewer (at most two, sharing one camera). When the last viewer stops, leaves
   or is revoked, the app closes every peer connection and releases the camera
   and microphone.
5. **Cabut semua sesi** revokes every viewer after one confirmation and turns
   the camera off at once.

The screen stays on and dims after 20 seconds without a touch, so the phone
can sit on a charger as a camera. Android may still stop the app if the
screen is turned off by the user or by an aggressive battery saver on some
phone brands; keep the app open on its camera screen.

**Jaringan** holds the server status, an optional own TURN server (`stun:`,
`stuns:`, `turn:`, `turns:`; username and credential only for `turn:` and
`turns:`) and the temperature limits. Own TURN settings are stored encrypted
on the phone and never sent to the server; they are merged with the server's
`ice-config` the same way the viewer PWA does.

The battery temperature is checked on every battery update. From 43 °C the
stream drops from 720p at 20 fps to 480p at 10 fps and the screen band turns
clay. From 46 °C the camera, microphone and stream stop and the app
disconnects until the phone cools below 43 °C. Both limits can be changed in
**Jaringan**.

For development against a server on your computer, run
`adb reverse tcp:8080 tcp:8080` and use `http://127.0.0.1:8080`. Plain HTTP is
allowed only for `127.0.0.1` and `localhost`, and only in debug builds; release
builds accept TLS only.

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

# camera app
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug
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
- The camera app keeps its token and own TURN settings encrypted with an Android
  Keystore key, excludes them from backups, and sets `FLAG_SECURE` on the setup,
  settings, and pairing screens to block screenshots and screen recording.

See [docs/threat-model.md](docs/threat-model.md) for the full threat model,
residual risks and rollback steps.

## License

MIT — see [LICENSE](LICENSE).
