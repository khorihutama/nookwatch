# Nookwatch threat model

Scope: the Go signaling server (`server/`), the viewer PWA (`web/`) and the
protocol between them and the camera app (see `protocol.md`). The Android
camera app is specified by the protocol but not yet part of this repository.

## Assets

| Asset | Where it lives | Why it matters |
| --- | --- | --- |
| Live video and audio of a child's room | camera and viewers only, never the server | privacy of the household |
| Device tokens | camera storage, viewer `localStorage`; server keeps SHA-256 hashes | a token grants watching rights |
| Pairing code and QR secret | camera screen for up to 120 s; server keeps hashes | grants a new viewer token once |
| TURN provider keys | server environment variables | cost and abuse of relay quota |
| BYO-TURN credentials | viewer `localStorage` only | the user's own relay account |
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
| **Spoofing** | Guessing a pairing code; replaying a QR; stealing a token | 6-digit code lives 30 to 600 s (default 120), single use enforced in one SQLite transaction; QR secret is 32 random bytes and burns after 5 wrong tries; redeem failures blocked after 5 per IP per 5 min and 100 per 5 min server-wide; tokens are 256-bit, hashed at rest, compared in constant time | Code space is 10^6; with the global failure cap an attacker gets about 40 guesses per code lifetime, roughly 1 in 25,000 per live code |
| | A device posing as the camera | Role stored server-side; the role matrix decides which message types each role may send; server-only types are refused | |
| | Cross-site WebSocket from a foreign page | `Origin` must equal the server host or `NW_ALLOWED_ORIGINS`; REST from a foreign origin gets `403 origin_not_allowed`; tokens go in the first message or `Authorization` header, never cookies | |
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
| **Denial of service** | Flooding redeem, handshakes or messages | Per-IP, per-device and global windows (see `protocol.md`); body limit 4 KB; WebSocket frame limit 48 KB; 200 messages per 10 s per connection; auth timeout 10 s; idle timeout 75 s; send queue of 64 messages, slow readers closed | Rate limits are in memory, per process, and reset on restart |
| | Exhausting TURN quota | ICE config limited to 20 per minute per device; credentials have a TTL; only authenticated devices receive them | A paired viewer can still use relay quota within its TTL |
| **Elevation of privilege** | A viewer revoking the camera | The camera cannot be revoked (`403`) | |
| | A viewer revoking other viewers | Allowed by design so any family member can cut a lost phone | A hostile paired viewer can revoke the others; it is recorded in the audit with its name |
| | A third viewer watching | At most 2 watchers; a third `watch_start` gets `viewer_limit_reached` | |
| | Anyone creating rooms | `NW_ENROLL_TOKEN` gates `POST /api/v1/cameras`; registrations limited to 5 per hour per IP | Without `NW_ENROLL_TOKEN` enrollment is open (the server logs a warning at start). Set it on any internet-facing server |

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
  allows only the camera for this origin, HSTS when served over TLS.
- **Transport:** the PWA accepts only `https://`/`wss://` signaling URLs, with
  `http://`/`ws://` allowed for `localhost` and `127.0.0.1` during development.
  The Go server speaks plain HTTP and is meant to run behind a TLS terminator
  (reverse proxy or tunnel) in production.
- **Camera exposure:** the camera only makes outbound connections (WSS to the
  server, ICE for media). It opens no listening port.
- **Session end:** revoke writes to the database first, then sends
  `session_revoked`, closes the socket with `4403`, and the PWA tears down the
  peer connection. A revoked token cannot reconnect.
- **Least data:** the server stores names, hashes, timestamps and audit
  events. No video, audio, SDP or TURN credential is stored.

## Deployment notes

- Set `NW_ENROLL_TOKEN` (24+ random characters) on every server reachable from
  the internet.
- Terminate TLS in front of the server and set `NW_PUBLIC_URL` to the public
  `https://` origin.
- Set `NW_CLIENT_IP_HEADER` only behind a proxy that overwrites that header
  (for example `CF-Connecting-IP` or `X-Real-IP` set by your own proxy).
  Otherwise clients could spoof their IP and dodge per-IP limits.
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
| G1-1 | Android minimum SDK | Android app, not in this repository yet |
| G1-2 | WS auth, per-message authorization, rate limits, audit, revoke | `server/internal/signal`, `server/internal/api`, `server/internal/store` and their tests |
| G1-3 | Configurable signaling URL; BYO-TURN client-only; no credentials in logs or database | `web/src/components/NetworkPanel.tsx`, `web/src/lib/storage.ts`, `web/src/lib/ice.ts`, end-to-end BYO-TURN test |
| G1-4 | TURN adapters and URI validation | `server/internal/turn`, `web/src/lib/validate.ts` |
| G1-5 | No default credentials; camera has no listening port; WSS; DTLS-SRTP | `server/internal/config`, protocol design, PWA URL checks |
| G1-6 | One camera, two viewers, start/stop, unauthorized refused, revoke | hub tests and the end-to-end flow with the camera simulator |
| G1-7 | Same Wi-Fi uses a direct path, read from ICE statistics | `web/src/lib/icePath.ts`, end-to-end "P2P lokal" check |
| G1-8 | Browsers, audio after a user gesture, Wake Lock | `web/src/lib/viewer.ts`, `web/src/lib/wakeLock.ts` |
| G1-9 | Phone model and thermal behaviour | needs real devices |
| G1-10 | Negative tests | store, signal, api, turn and end-to-end tests |
| G1-11 | Revoke closes WebSocket and peer connection; rate limits | hub tests and the end-to-end revoke step |
| G1-12 | Threat model, findings, secret check, rollback | this document |
| G1-13 | Local repository | this repository, not pushed |

## Not yet verified

- The Android camera app and its behaviour on real phones (battery, heat,
  background limits).
- Real iOS Safari, including Wake Lock in standalone mode and audio unlock.
- TURN relays with real provider accounts and viewing across different
  networks or strict NAT.
