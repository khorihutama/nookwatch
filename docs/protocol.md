# Nookwatch protocol

This document describes the contract between the camera app, the viewer PWA and
the signaling server: REST endpoints, the WebSocket (WSS) signaling channel and
the audit events. Media (video and audio) never passes through the server. It
flows between the camera and each viewer over WebRTC with DTLS-SRTP, directly
or through a TURN relay.

## Roles

| Role | Created by | May |
| --- | --- | --- |
| `camera` | `POST /api/v1/cameras` | open pairings, send offers and ICE candidates, revoke viewers |
| `viewer` | redeeming a pairing | start and stop watching, send answers and ICE candidates, revoke viewers |

Each camera owns one room. Viewers belong to the room of the camera that paired
them. Every lookup (devices, audit, signaling targets) is scoped to the
caller's room; a device of another room is reported as `not_found`.

## Tokens

- Format: `nw1.<device_id>.<secret>`. The secret is 32 random bytes, base64url.
- The server stores only the SHA-256 hash of the secret and compares in
  constant time. Tokens are never written to logs or to the audit log.
- REST: `Authorization: Bearer <token>`.
- WebSocket: the token is sent in the first message, never in the URL.
- A revoked token answers `401 session_revoked` on REST and closes the
  WebSocket with code `4403`.

IDs are `dev_`, `room_` or `pair_` followed by 32 hex characters.

## REST API

All bodies are JSON (`Content-Type: application/json`, at most 4 KB, unknown
fields rejected, a single object). Errors look like:

```json
{ "error": { "code": "pairing_expired", "message": "..." } }
```

Responses carry `Cache-Control: no-store`.

| Method and path | Auth | Purpose |
| --- | --- | --- |
| `GET /healthz` | none | `{"status":"ok","service":"nookwatch"}`; open to any origin so a viewer can test a server |
| `POST /api/v1/cameras` | enrollment header if configured | register a camera and its room |
| `POST /api/v1/pairings` | camera | open a one-time pairing (QR + 6-digit code) |
| `POST /api/v1/pairings/redeem` | none | redeem a code or QR secret, receive a viewer token |
| `GET /api/v1/me` | any device | own device and room |
| `GET /api/v1/devices` | any device | devices of the room with `online`, `watching`, `you` |
| `DELETE /api/v1/devices/{id}` | any device | revoke one viewer of the room |
| `POST /api/v1/devices/revoke-all` | any device | revoke every viewer of the room |
| `GET /api/v1/audit?limit=n` | any device | newest audit events of the room (1 to 200) |
| `GET /api/v1/ice-config` | any device | ICE servers from the server's TURN provider |
| `GET /api/v1/ws` | first message | WebSocket signaling |

### Register a camera

```http
POST /api/v1/cameras
X-Nookwatch-Enroll: <NW_ENROLL_TOKEN>

{ "room_name": "Kamar bayi", "device_name": "HP kamera" }
```

`201 {"device_id","room_id","token"}`. Without the right enrollment header the
answer is `401 enroll_token_required` (only when `NW_ENROLL_TOKEN` is set).
Names are 1 to 40 characters with no control or format characters.

### Open a pairing (camera)

`201`:

```json
{
  "pairing_id": "pair_…",
  "code": "482913",
  "secret": "<43 chars base64url>",
  "expires_at": "2026-12-12T04:02:00Z",
  "ttl_seconds": 120,
  "qr_uri": "nookwatch://pair?id=pair_…&k=<secret>&v=1"
}
```

- Lifetime: `NW_PAIRING_TTL_SECONDS` (default 120, allowed 30 to 600).
- Opening a new pairing expires the older live pairings of the room.
- The code is unique among live pairings.

#### QR URI

`nookwatch://pair?v=1&id=<pairing_id>&k=<secret>[&s=<server origin>]`

`s` is added when `NW_PUBLIC_URL` is set. The PWA accepts `s` only as an
`https://` origin, or `http://` for `localhost` and `127.0.0.1`.

### Redeem a pairing

```json
{ "code": "482913", "device_name": "iPhone Ibu" }
```

or

```json
{ "pairing_id": "pair_…", "secret": "…", "device_name": "iPhone Ibu" }
```

Mixing both forms is `400 bad_request`.

| Status | Code | Meaning |
| --- | --- | --- |
| 201 | | `{"device_id","room_id","room_name","role":"viewer","token"}` |
| 400 | `pairing_invalid` | unknown code or wrong secret |
| 410 | `pairing_expired` | past its lifetime |
| 410 | `pairing_used` | already redeemed (one use only, enforced atomically) |
| 429 | `rate_limited` | too many failures, see below; `Retry-After` is set |

Five wrong secrets for one QR pairing burn it.

### ICE config

`200 {"ice_servers":[{"urls":[…],"username":…,"credential":…}],"provider":"stun-only","ttl_seconds":3600}`

`502 ice_unavailable` when the provider fails. The endpoint takes no input.
Client-side BYO-TURN settings are never sent to the server (see below).

## Rate limits

| Limit | Value | Key |
| --- | --- | --- |
| Camera registrations | 5 per hour | IP |
| Redeem requests | 20 per minute | IP |
| Redeem failures | 5 per 5 minutes, then blocked (even with the right code) | IP |
| Redeem failures, global | 100 per 5 minutes | server |
| Pairings opened | 10 per minute | camera |
| Authenticated calls | 120 per minute | device |
| ICE config | 20 per minute | device |
| Bad tokens (REST and WebSocket) | 10 per 5 minutes, then blocked | IP |
| WebSocket handshakes | 30 per minute | IP |
| WebSocket messages | 200 per 10 seconds, then close `4429` | connection |

The client IP is the TCP peer address, or the first value of
`NW_CLIENT_IP_HEADER` when the server runs behind a trusted proxy.

## WebSocket signaling

`GET /api/v1/ws` (use `wss://` outside local development).

- The `Origin` header must be the server's own host or listed in
  `NW_ALLOWED_ORIGINS`; other origins get `403`.
- Frames are text JSON, at most 48 KB, one object per frame, unknown fields
  rejected.
- The first message must arrive within 10 seconds:

```json
{ "type": "auth", "token": "nw1.dev_….…" }
```

- Reply: `{"type":"auth_ok","device":{"id","role","name","room_id"}}`,
  followed by `state`. A second connection of the same device replaces the
  first (`4409`).
- Idle connections close after 75 seconds; clients send `ping` every 25 seconds.

### Messages a client may send

| Type | Camera | Viewer | Fields |
| --- | --- | --- | --- |
| `ping` | ✓ | ✓ | |
| `watch_start` | — | ✓ | |
| `watch_stop` | — | ✓ | |
| `offer` | ✓ | — | `to` (viewer id), `sdp` |
| `answer` | — | ✓ | `sdp`, optional `to` (must be the room's camera) |
| `ice_candidate` | ✓ | ✓ | `to` for the camera, `candidate` (`RTCIceCandidateInit`) |
| `revoke` | ✓ | ✓ | `device_id` (a viewer of the room) |
| `revoke_all` | ✓ | ✓ | |
| `camera_switch` | — | ✓ | |
| `camera_facing` | ✓ | — | `facing` (`"back"` or `"front"`) |

Every message is checked for role, field shape, room, session state and
target. SDP is at most 32 KB and starts with `v=0`; a candidate is at most
1024 characters and starts with `candidate:` (empty means end of candidates).
`token` is accepted only in `auth`. Server-only types sent by a client are
refused with `forbidden`.

### Messages the server sends

| Type | To | Fields |
| --- | --- | --- |
| `auth_ok` | sender | `device` |
| `pong` | sender | |
| `state` | everyone in the room | `state`: `camera_online`, `watching`, `limit`, `viewers_online`, `you_watching`, optional `camera_facing` |
| `stream_start` | camera | `viewer_id`, `viewer_name`, `first` |
| `stream_stop` | camera | `viewer_id`, `reason`, `last` |
| `offer` / `answer` / `ice_candidate` | peer | `from`, `sdp` or `candidate` |
| `camera_switch` | camera | `from` (watching viewer id) |
| `camera_offline` | viewers | |
| `session_revoked` | revoked viewer | `by` (name of the device that revoked it) |
| `error` | sender | `code`, `request_type`, `message` |

`stream_stop.reason` is `viewer_stopped`, `viewer_left`, `viewer_replaced` or
`viewer_revoked`. When `last` is true no viewer is watching any more and the
camera must turn its camera and microphone off.

### Flow

```mermaid
sequenceDiagram
  participant V as Viewer
  participant S as Server
  participant C as Camera
  V->>S: watch_start
  S->>C: stream_start {viewer_id, first}
  C->>S: offer {to: viewer_id, sdp}
  S->>V: offer {from: camera_id, sdp}
  V->>S: answer {sdp}
  S->>C: answer {from: viewer_id, sdp}
  V-->>C: ice_candidate (both ways, relayed)
  Note over V,C: media flows peer to peer (DTLS-SRTP)
  V->>S: watch_stop
  S->>C: stream_stop {viewer_id, last: true}
```

The camera is always the offerer and the viewer only receives media
(`recvonly`). The camera's network never listens for inbound connections: both
sides reach the server outbound, and ICE opens the media path.

### Viewer limit

At most 2 viewers watch at once. A third `watch_start` gets
`error {code: "viewer_limit_reached"}` and an audit event. When a watcher
stops, leaves or is revoked, a slot frees up.

### Error codes

`unauthorized`, `forbidden`, `bad_message`, `rate_limited`,
`viewer_limit_reached`, `camera_offline`, `not_watching`, `unknown_peer`,
`session_revoked`, `not_found`, `internal`.

### Close codes

| Code | Meaning | Client should |
| --- | --- | --- |
| 4400 | protocol error (bad first message) | not retry |
| 4401 | unauthorized | stop, pair again |
| 4403 | session revoked | stop, show the revoked state |
| 4408 | too slow (auth timeout or full send queue) | retry with backoff |
| 4409 | replaced by a newer connection of the same device | stop |
| 4429 | rate limited | retry later |

## Audit events

The audit log is append-only: SQLite triggers abort any `UPDATE` or `DELETE`.
Each event stores time, device id, event name, a short detail, IP and user
agent. Tokens, pairing secrets, codes, SDP and TURN credentials are never
stored.

| Event | When |
| --- | --- |
| `camera_registered` | a camera registers |
| `pairing_opened` | the camera opens a pairing |
| `pair_created` | a viewer redeems a pairing |
| `pair_failed` | a redeem fails (wrong, expired or used) |
| `auth_failed` | a bad or revoked token is used |
| `camera_connected` / `camera_disconnected` | camera socket opens or closes |
| `viewer_connected` / `viewer_disconnected` | viewer socket opens or closes |
| `stream_started` | the first viewer starts watching (camera turns on) |
| `watch_started` / `watch_stopped` | a viewer starts or stops watching |
| `camera_switch` | a watching viewer asks the camera to switch front/back lens |
| `stream_stopped` | the last viewer stops (camera turns off), with duration |
| `viewer_limit_reached` | a third viewer is refused |
| `session_revoked` | a viewer is revoked, with who revoked it |
| `message_rejected` | a message is refused for role or target |
| `rate_limited` | a rate limit triggers |

## BYO-TURN (viewer side only)

A viewer may add its own TURN server in the Network tab. The URL, username and
credential are kept in the browser's `localStorage` only and passed straight
to `RTCPeerConnection`. They are never sent to the Nookwatch server: the
`ice-config` endpoint takes no input and the WebSocket rejects unknown fields.
Reset removes them.

Allowed ICE URIs on both server and client: `stun:`, `stuns:`, `turn:`,
`turns:` (lower case), host and optional port, and for `turn`/`turns` only
`?transport=udp|tcp`. Paths, user info, fragments, whitespace and non-ASCII
characters are rejected.

## Server configuration

| Variable | Default | Notes |
| --- | --- | --- |
| `NW_HTTP_ADDR` | `127.0.0.1:8080` | listen address |
| `NW_DB_PATH` | `nookwatch.db` | SQLite file |
| `NW_STATIC_DIR` | empty | serve the PWA build from this folder |
| `NW_PUBLIC_URL` | empty | origin put in QR codes (`https://`) |
| `NW_ALLOWED_ORIGINS` | empty | extra browser origins, comma separated |
| `NW_CLIENT_IP_HEADER` | empty | client IP header set by a trusted proxy |
| `NW_ENROLL_TOKEN` | empty | at least 24 characters; required to register cameras when set |
| `NW_PAIRING_TTL_SECONDS` | `120` | 30 to 600 |
| `NW_TURN_TTL_SECONDS` | `3600` | 60 to 86400 |
| `NW_TURN_PROVIDER` | `stun-only` | `stun-only`, `cloudflare`, `metered`, `coturn-hmac` |
| `NW_STUN_URLS` | `stun:stun.cloudflare.com:3478` | `stun:`/`stuns:` only |
| `NW_CF_TURN_KEY_ID`, `NW_CF_TURN_KEY_TOKEN` | | Cloudflare Realtime TURN |
| `NW_METERED_APP`, `NW_METERED_API_KEY` | | Metered TURN |
| `NW_COTURN_URLS`, `NW_COTURN_SECRET` | | coturn `use-auth-secret`, secret at least 32 characters |

Invalid or incomplete settings stop the server at start (fail closed).
