# Nookwatch threat model

Scope: the Go signaling server (`server/`), the viewer PWA (`web/`), the
Android camera app (`android/`) and the protocol between them (see
`protocol.md`).

## Assets

| Asset | Where it lives | Why it matters |
| --- | --- | --- |
| Live video and audio of a child's room | camera and viewers only, never the server | privacy of the household |
| Device tokens | camera app: AES-256-GCM with an Android Keystore key; viewer `localStorage`; server keeps SHA-256 hashes | a token grants watching rights |
| Pairing code and QR secret | camera screen for up to 120 s; server keeps hashes | grants a new viewer token once |
| TURN provider keys | server environment variables | cost and abuse of relay quota |
| BYO-TURN credentials | viewer `localStorage`; camera app encrypted like the token | the user's own relay account |
| Camera and microphone | the camera phone | must be on only while a paired viewer watches |
| Audit log | SQLite, append-only | who watched and when |
| Enrollment token | server environment, camera setup | controls who may create rooms |

## Trust boundaries

```mermaid
flowchart LR
  C[Camera app] -- WSS + REST, outbound only --> S[Signaling server]
  V[Viewer PWA] -- WSS + REST --> S
  S -- HTTPS --> T[TURN provider API]
  C <-. DTLS-SRTP media, P2P or TURN .-> V
```

1. Internet to server: every request is untrusted until a token is verified.
2. Device to device inside a room: a viewer is trusted to watch, not to act
   as the camera or reach other rooms.
3. Server to TURN provider: outbound HTTPS with a fixed host, no redirects,
   capped response size.
4. Browser storage: anything in `localStorage` is readable by script on the
   PWA origin.

## STRIDE

| Threat | Example | Controls | Residual risk |
| --- | --- | --- | --- |
| **Spoofing** | Guessing a pairing code; replaying a QR; stealing a token | 6-digit code lives 30 to 600 s (default 120), single use enforced in one SQLite transaction; QR secret is 32 random bytes and burns after 5 wrong tries; redeem failures blocked after 5 per IP per 5 min and 100 per 5 min server-wide; tokens are 256-bit, hashed at rest, compared in constant time | Code space is 10^6; because the global failure cap uses a fixed 5-minute window, an attacker can spend all 100 global guesses during one 120 s code lifetime (worst-case ~1 in 10,000 per live code), and exhausting that cap also causes a 5-minute global pairing DoS across the server |
| | A device posing as the camera | Role stored server-side; the role matrix decides which message types each role may send; server-only types are refused | |
| | Cross-site WebSocket from a foreign page | `Origin` must pass `config.Origin` (`https`, or `http` for loopback only) and match `NW_PUBLIC_URL`, `NW_ALLOWED_ORIGINS`, or same-host fallback when `NW_PUBLIC_URL` is unset; REST from a foreign origin gets `403 origin_not_allowed`; tokens go in the first message or `Authorization` header, never cookies | |
| **Tampering** | Injecting SDP or ICE into another room | Targets resolved only inside the sender's room; viewers may only signal their own camera while watching; SDP and candidates validated for size and prefix | A malicious server operator could rewrite SDP fingerprints (see Information disclosure) |
| | Editing the audit log | SQLite triggers abort `UPDATE` and `DELETE` on `audit_events` | A user with file access can still delete the database file |
| | Smuggling fields through signaling | Strict JSON decoding: one object, known fields only, `token` only in `auth` | |
| **Repudiation** | "I never watched" | Audit events for pairing, connect, watch start and stop, camera on and off, revoke, limit reached, rejected messages | Audit is per room and stored on the same server; no external log shipping yet |
| **Information disclosure** | Tokens or TURN keys in logs | Request logs record method, path, status and duration only; errors from the Metered adapter hide the URL that carries the API key; tests grep the database and logs for tokens, secrets and canaries | |
| | BYO-TURN credentials reaching the server | Stored only in `localStorage`; `ice-config` takes no input; unknown WebSocket fields are rejected; an end-to-end test captures every request and frame and greps the server database and log for canary values | |
| | Token theft through XSS | Strict CSP (`script-src 'self'`, no inline script, `object-src 'none'`, `frame-ancestors 'none'`); no third-party scripts or fonts; React escapes output | A future XSS bug would expose the viewer token; revoke from another device cuts it |
| | Media interception | Media is DTLS-SRTP end to end between camera and viewer; the server never relays media; TURN relays see ciphertext only | The DTLS fingerprint travels in SDP through the server, so a compromised server could stage a man-in-the-middle. Out-of-band fingerprint checks are not implemented |
| | Room enumeration | Device and room IDs are 128-bit random; lookups across rooms answer `not_found` | |
| | Personal data in audit | IP and user agent are stored per event and visible to devices of the same room | Kept for accountability; no automatic retention limit yet |
| **Denial of service** | Flooding redeem, handshakes or messages | Per-IP (with IPv6 `/64` prefix grouping), per-device and global windows (see `protocol.md`) with bounded bucket memory (`16,384` hard cap, fail-closed on saturation) and sweep cooldown; WS `429` audit writes capped at 1 per IP per minute; body limit 4 KB; WebSocket frame limit 48 KB; 200 messages per 10 s per connection; auth timeout 10 s; idle timeout 75 s; send queue of 64 messages, slow readers closed | Rate limits are in memory, per process, and reset on restart; the global pairing failure cap intentionally trades temporary pairing availability against distributed brute force |
| | Exhausting TURN quota | ICE config limited to 20 per minute per device; credentials have a TTL; only authenticated devices receive them | A paired viewer can still use relay quota within its TTL |
| **Elevation of privilege** | A viewer revoking the camera | The camera cannot be revoked (`403`) | |
| | A viewer revoking other viewers | Allowed by design so any family member can cut a lost phone | A hostile paired viewer can revoke the others; it is recorded in the audit with its name |
| | A third viewer watching | At most 2 watchers; a third `watch_start` gets `viewer_limit_reached` | |
| | Anyone creating rooms | `NW_ENROLL_TOKEN` gates `POST /api/v1/cameras` with SHA-256 constant-time comparison and `AuthFailures` IP blocking; registrations limited to 5 per hour per IP | Without `NW_ENROLL_TOKEN` enrollment is open (the server logs a warning at start). Set it on any internet-facing server |

## Security controls

- **Fail-closed configuration:** an invalid TTL, origin, address, TURN URI or
  an incomplete provider setting stops the server at start. No secret has a
  default value.
- **TURN providers:** `stun-only` (default), `cloudflare`, `metered`,
  `coturn-hmac`. Every URI from a provider is checked against the allowlist
  (`stun:`, `stuns:`, `turn:`, `turns:`) and TURN entries without credentials
  are dropped. Provider calls use a 5 s timeout, no redirects and a 64 KB
  response cap.
- **Security headers:** CSP as above, `X-Content-Type-Options: nosniff`,
  `Referrer-Policy: no-referrer`, `X-Frame-Options: DENY`,
  `Cross-Origin-Opener-Policy: same-origin`, a `Permissions-Policy` that
  allows only the camera for this origin, and HSTS when served directly over
  TLS (when running behind a TLS terminator, set `Strict-Transport-Security`
  on the reverse proxy as in `deploy/Caddyfile` and `deploy/nginx.conf`).
  Static PWA hosts receive the same headers through `web/public/_headers`.
- **Static file safety:** `staticHandler` rejects request paths containing
  backslashes (`\`) with `404` before `os.Stat` and refuses directory listings.
- **Transport:** the PWA accepts only `https://`/`wss://` signaling URLs, with
  `http://`/`ws://` allowed for `localhost` and `127.0.0.1` during development.
  The Go server speaks plain HTTP and is meant to run behind a TLS terminator
  (reverse proxy or tunnel) in production.
- **Camera exposure:** in remote-server mode the camera only makes outbound
  connections (WSS to the server, ICE for media).
- **Session end:** revoke writes to the database first, then cuts live
  connections (`session_revoked` + close `4403`), and `Hub.join` rechecks
  revocation while holding the hub mutex before sending `auth_ok`, closing the
  TOCTOU race between `Authenticate` and registration. A revoked token cannot
  reconnect.
- **Least data:** the server stores names, hashes, timestamps and audit
  events. No video, audio, SDP or TURN credential is stored.

## Android camera app

| Concern | Control | Residual risk |
| --- | --- | --- |
| Camera or microphone on without a viewer | A pure Kotlin state machine (`core/CameraController.kt`) opens capture only on `stream_start` from the server and closes every peer connection and the capturer on the last `stream_stop`, revoke-all, signaling loss, capture failure or thermal cutoff. `RtcEngine` creates the WebRTC factory, encoder, camera capturer and audio module per session and disposes all of them, so nothing stays allocated in standby. JVM tests walk 2,000 random events and check that capture is on exactly when a viewer is listed | Android shows its own camera and microphone indicators; the app cannot stop a compromised OS from using the hardware |
| More than two viewers | The controller refuses a third `stream_start` locally, on top of the server limit | |
| Listening port on the phone | **Remote server mode:** outbound only (one WSS to the server, ICE with UDP candidates; `tcpCandidatePolicy` is disabled; no server socket opened). **Optional standalone LAN mode:** binds an embedded HTTP/WebSocket server strictly to the active private Wi-Fi IPv4 interface (`LanAddress.currentIpv4()`, never `0.0.0.0`, fails closed when Wi-Fi LAN is unavailable) | ICE binds ephemeral UDP ports for WebRTC media; in standalone LAN mode devices on the same Wi-Fi can reach the embedded HTTP/WS port (see Standalone LAN mode below) |
| Token theft from storage | Token and own TURN settings are encrypted with AES-256-GCM using a non-exportable Android Keystore key; `allowBackup` is off and data extraction rules exclude cloud backup and device transfer; a value that fails to decrypt is dropped | A rooted phone or malware with app-level access can use the key while the app runs |
| Token in logs | The app never logs tokens, the QR URI or TURN credentials; log lines pass through `Redact` (tokens, `Bearer`, `k=` QR secret, JSON secret fields); `toString` of sessions, pairings and ICE entries redacts secrets; unit tests check this | |
| Pairing code, enroll token, or BYO-TURN screen capture | `PairingDialog` and `MainActivity` (whenever `SETUP` or `SETTINGS` is shown) set `FLAG_SECURE` (no screenshots, recordings or recents thumbnail); the copied pairing code is marked sensitive on Android 13+ | Someone in the room can still read the screen |
| Cleartext traffic | Release builds deny cleartext everywhere through `network_security_config.xml`; the debug build allows HTTP only to `127.0.0.1` and `localhost` for `adb reverse`. The settings screen accepts only `https://`/`wss://`, or `http://`/`ws://` for loopback | |
| Native client and `Origin` | The app sends no `Origin` header; browsers always send one for WebSocket, so the server's origin check still blocks cross-site pages | |
| BYO-TURN reaching the server | Own TURN settings go only into the local `RTCConfiguration`; `ice-config` is a plain GET; unit tests check that no outgoing REST body, header, URL or WebSocket frame contains canary credentials | |
| Overheating | Battery temperature from `ACTION_BATTERY_CHANGED`: at 43 °C the stream drops to 480p at 10 fps, at 46 °C camera, microphone and stream stop and the WSS closes (viewers see the camera go offline); it reconnects below 43 °C and returns to 720p below 41 °C. Limits are configurable from 30 to 60 °C | Battery temperature lags the camera module; thresholds are conservative defaults until measured on real phones |
| App killed in the background | Foreground service of type `camera|microphone` started from the visible activity, with a permanent notification; the screen is kept on and dimmed | Some phone brands still kill foreground services; turning the screen off is not supported |
| Revoked or replaced camera token | Close code `4401`/`4403` stops reconnecting and shows the revoked state; `4409` stops and offers a manual reconnect | |

### Standalone LAN mode (optional)

When **Mode mandiri (Wi-Fi lokal)** is chosen during setup, the camera app runs
an embedded HTTP/1.1 + RFC 6455 WebSocket host (`host/LocalHttpServer.kt`,
`host/LocalHub.kt`, `host/LocalSqliteStore.kt`) serving the bundled viewer PWA
directly on the household Wi-Fi so no external PC or VPS is required.

| Concern | Control | Residual risk |
| --- | --- | --- |
| Exposure on cellular, hotspot, or VPN interfaces | `CameraService` binds `ServerSocket` explicitly to the active private Wi-Fi IPv4 address from `LanAddress.currentIpv4()` (never `0.0.0.0`) and refuses to start when no Wi-Fi LAN is active | Any device joined to the same Wi-Fi segment can reach the local port |
| Unauthenticated socket/thread exhaustion (`NW2-H1`) | Bounded worker pool (`24` global, `8` per IP) with `Semaphore` returning `503 Service Unavailable` immediately when full; `acceptLoop` catches non-fatal `Throwable`; WebSocket upgrade enforces a `10 s` pre-auth deadline (`4401`) and rejects all non-`auth` frames (including `Ping 0x9`) until `auth_ok` | A sustained local flood can still fill the 24 connection slots while active |
| Cross-site requests from another browser tab (`NW2-M1`, `NW2-L1`) | Strict same-origin check (`http://<Host>`) on `/api/v1/*`, `/api/v1/ws`, and `OPTIONS` (foreign `Origin` returns `403`, no wildcard reflection); strict `Content-Security-Policy`, `X-Content-Type-Options`, `Referrer-Policy`, `X-Frame-Options`, `Cross-Origin-Opener-Policy`, and `Permissions-Policy` on every response | Local HTTP pages still depend on network-level trust (see plaintext transport below) |
| Brute force & append-only SQLite flooding (`NW2-M2`, `NW2-L2`) | Per-IP `authFailures` (`10`/5 min), `redeemFailures` (`5`/5 min), global `redeemGlobalFailures` (`100`/5 min), and `wsHandshakes` (`30`/min) using bounded maps (`256` keys max, sweep cooldown, fail-closed); `rate_limited` and `auth_failed` SQLite audit writes capped at 1 per IP per minute; strict HTTP `Content-Length`/control-char/`Transfer-Encoding` checks, RFC 6455 `<= 125 B` control frame limit, `v=0` + `32 KiB` SDP validation, and expired pairing pruning | In-memory rate limits reset when the service restarts |
| Stale viewers after unregistering camera (`NW2-M3`) | `viewers` table is scoped by `room_id` (schema v2 revokes legacy un-scoped rows on upgrade) and `confirmUnregister()` deletes `nookwatch_local.db` when leaving local host mode | Revoking an individual viewer still requires using the viewer list or "Cabut semua sesi" |
| Plaintext HTTP/WS on shared or untrusted Wi-Fi (`NW2-M4`) | Setup screen and pairing dialog display an explicit warning that standalone mode uses plaintext HTTP/WS and is **for trusted home Wi-Fi only**; WebRTC media remains DTLS-SRTP | An active or passive attacker on the same Wi-Fi (for example public, cafe, or untrusted guest Wi-Fi) can sniff pairing codes or `nw1.*` tokens, tamper with the served PWA HTML/JS, or rewrite DTLS fingerprints in SDP. Use remote HTTPS/WSS mode on any untrusted network |

## Deployment notes

- Set `NW_ENROLL_TOKEN` (24+ random characters) on every server reachable from
  the internet.
- Terminate TLS in front of the server and set `NW_PUBLIC_URL` to the public
  `https://` origin.
- Set `NW_CLIENT_IP_HEADER` only behind a proxy that overwrites that header
  with a single client IP (for example `CF-Connecting-IP` or `X-Real-IP`).
  `X-Forwarded-For` and `Forwarded` are rejected at startup, and any header
  containing commas or multiple values fails safe to the TCP peer address.
- Keep TURN provider keys in the service environment or a secret manager, not
  in files under version control.
- Back up the SQLite file; it holds only hashes, but losing it un-pairs every
  device.

## Rollback

| Situation | Action |
| --- | --- |
| A phone with viewer access is lost | Revoke that device from any paired device, or "Cabut semua sesi viewer". Its token stops working at once |
| Enrollment token leaked | Change `NW_ENROLL_TOKEN` and restart. Existing devices keep working |
| TURN provider key leaked | Rotate the key at the provider, update the environment, restart. Switch `NW_TURN_PROVIDER=stun-only` while waiting; same-network viewing keeps working |
| Bad server release | Stop the service, start the previous binary with the same database. The schema is created with `CREATE … IF NOT EXISTS`, so an older binary reads the same file |
| Bad PWA release | Serve the previous `dist/` build. The service worker loads pages network-first, so viewers get the restored build on the next visit |
| Database suspected compromised | Stop the server, keep a copy for analysis, start with a new database file. All tokens become invalid; pair the camera and viewers again |

## Gate 1 checklist mapping

The checklist items are numbered in the order they appear in the Gate 1
scope:

| Item | Topic | Where it is covered |
| --- | --- | --- |
| G1-1 | Android minimum SDK; camera and encoder on demand | `android/app/build.gradle.kts` (minSdk 26, targetSdk 35), `android/.../core/CameraController.kt`, `android/.../rtc/RtcEngine.kt`, `CameraControllerTest` |
| G1-2 | WS auth, per-message authorization, rate limits, audit, revoke | `server/internal/signal`, `server/internal/api`, `server/internal/store` and their tests |
| G1-3 | Configurable signaling URL; BYO-TURN client-only; no credentials in logs or database | `web/src/components/NetworkPanel.tsx`, `web/src/lib/storage.ts`, `web/src/lib/ice.ts`, end-to-end BYO-TURN test |
| G1-4 | TURN adapters and URI validation | `server/internal/turn`, `web/src/lib/validate.ts` |
| G1-5 | No default credentials; camera has no listening port; WSS; DTLS-SRTP | `server/internal/config`, protocol design, PWA URL checks, Android network security config and `RtcEngine` (outbound only, TCP candidates off) |
| G1-6 | One camera, two viewers, start/stop, unauthorized refused, revoke | hub tests, the end-to-end flow with the camera simulator, `CameraControllerTest` |
| G1-7 | Same Wi-Fi uses a direct path, read from ICE statistics | `web/src/lib/icePath.ts`, end-to-end "P2P lokal" check; the camera app reads the nominated candidate pair in `RtcEngine.pollPaths` |
| G1-8 | Browsers, audio after a user gesture, Wake Lock | `web/src/lib/viewer.ts`, `web/src/lib/wakeLock.ts` |
| G1-9 | Phone model and thermal behaviour | battery, charging and temperature shown in the app; throttle and cutoff in `core/Thermal.kt` with `ThermalGuardTest`; measurements on real phones still needed |
| G1-10 | Negative tests | store, signal, api, turn and end-to-end tests |
| G1-11 | Revoke closes WebSocket and peer connection; rate limits | hub tests and the end-to-end revoke step |
| G1-12 | Threat model, findings, secret check, rollback | this document |
| G1-13 | Local repository | this repository, not pushed |

## Not yet verified

- The Android camera app on real phones: real camera and hardware encoder,
  battery drain and heat over hours (D7), background limits of specific
  phone brands, and a direct LAN path between a phone and the PWA. The JVM
  tests cover the state machine, thermal guard, validation, protocol and
  REST/WebSocket clients, not the device.
- Real iOS Safari, including Wake Lock in standalone mode and audio unlock.
- TURN relays with real provider accounts and viewing across different
  networks or strict NAT.
