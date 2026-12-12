package id.nookwatch.camera.host

import id.nookwatch.camera.core.Candidate
import id.nookwatch.camera.core.DeviceView
import id.nookwatch.camera.core.NameCheck
import id.nookwatch.camera.core.Pairing
import id.nookwatch.camera.core.Protocol
import id.nookwatch.camera.core.ServerMessage
import id.nookwatch.camera.core.checkName
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/** Persistent storage for viewers and append-only audit events in local host mode. */
interface LocalPersistence {
    data class StoredViewer(
        val id: String,
        val roomId: String,
        val name: String,
        val tokenHash: ByteArray,
        val createdAt: String,
        val lastSeenAt: String,
        val revokedAt: String? = null,
    )

    data class StoredAudit(
        val id: Long,
        val at: String,
        val deviceId: String,
        val event: String,
        val detail: String,
    )

    fun loadViewers(roomId: String): List<StoredViewer>
    fun insertViewer(viewer: StoredViewer)
    fun touchViewer(id: String, at: String)
    fun revokeViewer(roomId: String, id: String, at: String): Boolean
    fun revokeAllViewers(roomId: String, at: String): Int
    fun appendAudit(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String)
    fun recentAudit(limit: Int): List<StoredAudit>
}

/** Pure JVM persistence used in unit tests. */
class InMemoryPersistence : LocalPersistence {
    private val viewers = LinkedHashMap<String, LocalPersistence.StoredViewer>()
    private val audits = mutableListOf<LocalPersistence.StoredAudit>()
    private var nextAuditId = 1L

    override fun loadViewers(roomId: String): List<LocalPersistence.StoredViewer> =
        viewers.values.filter { it.roomId == roomId }

    override fun insertViewer(viewer: LocalPersistence.StoredViewer) {
        viewers[viewer.id] = viewer
    }

    override fun touchViewer(id: String, at: String) {
        viewers[id]?.let { viewers[id] = it.copy(lastSeenAt = at) }
    }

    override fun revokeViewer(roomId: String, id: String, at: String): Boolean {
        val v = viewers[id] ?: return false
        if (v.roomId != roomId || v.revokedAt != null) return false
        viewers[id] = v.copy(revokedAt = at)
        return true
    }

    override fun revokeAllViewers(roomId: String, at: String): Int {
        var count = 0
        for ((k, v) in viewers) {
            if (v.roomId == roomId && v.revokedAt == null) {
                viewers[k] = v.copy(revokedAt = at)
                count++
            }
        }
        return count
    }

    override fun appendAudit(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String) {
        audits += LocalPersistence.StoredAudit(nextAuditId++, at, deviceId, event, detail)
    }

    override fun recentAudit(limit: Int): List<LocalPersistence.StoredAudit> =
        audits.asReversed().take(limit.coerceIn(1, 200))
}

/** Minimal WebSocket handle owned by LocalHttpServer. */
interface ViewerSocket {
    fun sendText(text: String): Boolean
    fun close(code: Int, reason: String)
}

/** In-process link from LocalHub to CameraService/CameraController. */
interface CameraBridge {
    fun onCameraMessage(message: ServerMessage)
    fun onDevicesChanged() = Unit
}

/** HTTP response produced by LocalHub for /healthz and /api/v1/.... */
data class HttpReply(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Pure-Kotlin local signaling, pairing, auth and audit hub that mirrors
 * docs/protocol.md inside the Android camera app for zero-server Wi-Fi use.
 *
 * Tokens are hashed with SHA-256 and compared in constant time; plaintext
 * tokens, pairing secrets, codes, SDP and BYO-TURN credentials are never
 * stored or written to the audit log.
 */
class LocalHub(
    val roomId: String,
    val roomName: String,
    val cameraId: String,
    val cameraName: String,
    private val cameraCreatedAt: String,
    private val persistence: LocalPersistence,
    private val bridge: CameraBridge,
    private val stunUrls: List<String> = listOf("stun:stun.cloudflare.com:3478"),
    private val pairingTtlSeconds: Int = 120,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private data class ActivePairing(
        val id: String,
        val code: String,
        val secretHash: ByteArray,
        val expiresAtMs: Long,
        var used: Boolean = false,
        var wrongSecrets: Int = 0,
    )

    private class Connection(
        val connId: String,
        val socket: ViewerSocket,
        val ip: String,
        val ua: String,
        var viewerId: String? = null,
    )

    private sealed interface Action {
        data class Send(val socket: ViewerSocket, val text: String) : Action
        data class Close(val socket: ViewerSocket, val code: Int, val reason: String) : Action
        data class ToCamera(val message: ServerMessage) : Action
        data object DevicesChanged : Action
    }

    /**
     * Bounded fixed-window rate limiter with sweep cooldown and fail-closed
     * saturation so an unauthenticated flood of unique keys cannot grow memory
     * without bound or cause O(N^2) scans.
     */
    private class BoundedWindow(
        private val max: Int,
        private val windowMs: Long,
        private val maxKeys: Int = MAX_RATE_KEYS,
        private val sweepCooldownMs: Long = SWEEP_COOLDOWN_MS,
    ) {
        private data class Bucket(var startMs: Long, var count: Int)

        private val buckets = HashMap<String, Bucket>()
        private var lastSweepMs = Long.MIN_VALUE

        val size: Int
            get() = buckets.size

        private fun sweep(nowMs: Long) {
            if (buckets.size < SWEEP_AT) return
            if (lastSweepMs != Long.MIN_VALUE && nowMs - lastSweepMs < sweepCooldownMs) return
            lastSweepMs = nowMs
            val it = buckets.entries.iterator()
            while (it.hasNext()) {
                if (nowMs - it.next().value.startMs >= windowMs) it.remove()
            }
        }

        private fun lookup(key: String, nowMs: Long): Bucket? {
            val b = buckets[key] ?: return null
            if (nowMs - b.startMs >= windowMs) {
                buckets.remove(key)
                return null
            }
            return b
        }

        private fun getOrCreate(key: String, nowMs: Long): Bucket? {
            val existing = buckets[key]
            if (existing != null) {
                if (nowMs - existing.startMs >= windowMs) {
                    existing.startMs = nowMs
                    existing.count = 0
                }
                return existing
            }
            sweep(nowMs)
            if (buckets.size >= maxKeys) return null
            return Bucket(nowMs, 0).also { buckets[key] = it }
        }

        /** Counts one event and returns null if allowed, or Retry-After seconds if denied. */
        fun allow(key: String, nowMs: Long): Long? {
            val b = getOrCreate(key, nowMs) ?: return ((sweepCooldownMs + 999) / 1000).coerceAtLeast(1)
            b.count++
            if (b.count <= max) return null
            return retryAfterSeconds(b, nowMs)
        }

        /** Counts one failure without checking. */
        fun fail(key: String, nowMs: Long) {
            getOrCreate(key, nowMs)?.let { it.count++ }
        }

        /** Returns Retry-After seconds if blocked, without allocating a bucket for clean keys. */
        fun blockedRetryAfter(key: String, nowMs: Long): Long? {
            val b = lookup(key, nowMs) ?: return null
            if (b.count < max) return null
            return retryAfterSeconds(b, nowMs)
        }

        private fun retryAfterSeconds(b: Bucket, nowMs: Long): Long {
            val waitMs = windowMs - (nowMs - b.startMs)
            return ((waitMs + 999) / 1000).coerceAtLeast(1)
        }
    }

    private val lock = Any()
    private val viewers = LinkedHashMap<String, LocalPersistence.StoredViewer>()
    private val pairings = LinkedHashMap<String, ActivePairing>()
    private val connections = LinkedHashMap<String, Connection>()
    private val viewerConn = HashMap<String, Connection>()
    private val watching = LinkedHashSet<String>()
    private val redeemFailures = BoundedWindow(REDEEM_MAX_FAILS, RATE_WINDOW_MS)
    private val redeemGlobalFailures = BoundedWindow(REDEEM_GLOBAL_MAX_FAILS, RATE_WINDOW_MS, maxKeys = 4)
    private val authFailures = BoundedWindow(AUTH_MAX_FAILS, RATE_WINDOW_MS)
    private val wsHandshakes = BoundedWindow(WS_HANDSHAKES_PER_MIN, AUDIT_THROTTLE_WINDOW_MS)
    private val auditThrottle = BoundedWindow(1, AUDIT_THROTTLE_WINDOW_MS)
    private var cameraOnline = true
    private var cameraFacing: String? = null
    private var streamStartedAtMs: Long? = null

    init {
        persistence.loadViewers(roomId).forEach { viewers[it.id] = it }
    }

    /** Exposed for regression tests verifying bounded memory caps. */
    internal fun rateBucketCountForTest(): Int = synchronized(lock) {
        maxOf(redeemFailures.size, authFailures.size, wsHandshakes.size, auditThrottle.size)
    }

    /** Exposed for regression tests verifying expired/used pairings are pruned. */
    internal fun activePairingCountForTest(): Int = synchronized(lock) { pairings.size }

    // ---------- Camera-side calls ----------

    fun setCameraOnline(online: Boolean) {
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            if (cameraOnline == online) return
            cameraOnline = online
            if (!online) cameraFacing = null
            if (!online && watching.isNotEmpty()) {
                val now = isoNow()
                watching.forEach { vid ->
                    auditLocked(now, vid, "watch_stopped", "camera_offline", "", "")
                }
                watching.clear()
                auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), "", "")
                streamStartedAtMs = null
            }
            broadcastStateLocked(actions)
            actions += Action.DevicesChanged
        }
        runActions(actions)
    }

    /** Opens a one-time pairing. If [baseUrl] is set, encodes an HTTP LAN fragment QR for phone cameras. */
    fun openPairing(baseUrl: String? = null): Pairing {
        val nowMs = clock()
        val now = iso(nowMs)
        val expiresAtMs = nowMs + pairingTtlSeconds * 1000L
        val id = "pair_" + hex(16)
        val secret = base64Url(32)
        val code = nextUniqueCode()
        val qr = if (!baseUrl.isNullOrBlank()) {
            val clean = baseUrl.trimEnd('/')
            "$clean/#pair=v1&id=$id&k=$secret"
        } else {
            "nookwatch://pair?v=1&id=$id&k=$secret"
        }
        synchronized(lock) {
            pairings.entries.removeIf { it.value.used || nowMs >= it.value.expiresAtMs }
            pairings.values.forEach { it.used = true }
            pairings[id] = ActivePairing(id, code, sha256(secret), expiresAtMs)
            auditLocked(now, cameraId, "pairing_opened", id, "", "")
        }
        return Pairing(pairingId = id, code = code, expiresAtMs = expiresAtMs, ttlSeconds = pairingTtlSeconds, qrUri = qr)
    }

    fun devicesForCamera(): List<DeviceView> = synchronized(lock) {
        val out = mutableListOf<DeviceView>()
        out += DeviceView(cameraId, "camera", cameraName, cameraOnline, watching.isNotEmpty(), revoked = false)
        viewers.values.filter { it.revokedAt == null }.forEach { v ->
            out += DeviceView(v.id, "viewer", v.name, viewerConn.containsKey(v.id), watching.contains(v.id), revoked = false)
        }
        out
    }

    fun revokeAllFromCamera(): Int {
        val actions = mutableListOf<Action>()
        val count: Int
        synchronized(lock) {
            count = revokeAllLocked(cameraId, "", "", actions)
        }
        runActions(actions)
        return count
    }

    /** Routes camera signaling (camera_facing, offer, or ICE candidate) to authenticated viewers. */
    fun sendFromCamera(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = o.optString("type")
        if (type == "camera_facing") {
            val facing = o.optString("facing")
            if (!Protocol.isValidFacing(facing)) return
            val actions = mutableListOf<Action>()
            synchronized(lock) {
                cameraFacing = facing
                broadcastStateLocked(actions)
            }
            runActions(actions)
            return
        }
        val to = o.optString("to")
        if (to.isEmpty()) return
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            val v = viewers[to]
            val c = viewerConn[to]
            if (v == null || v.revokedAt != null || c == null || !watching.contains(to)) return
            val payload = when (type) {
                "offer" -> {
                    val sdp = o.optString("sdp")
                    if (sdp.isEmpty()) return
                    JSONObject().put("type", "offer").put("from", cameraId).put("sdp", sdp).toString()
                }
                "ice_candidate" -> {
                    val cand = o.optJSONObject("candidate") ?: return
                    JSONObject().put("type", "ice_candidate").put("from", cameraId).put("candidate", cand).toString()
                }
                else -> return
            }
            actions += Action.Send(c.socket, payload)
        }
        runActions(actions)
    }

    // ---------- REST endpoints ----------

    fun handleRest(
        method: String,
        path: String,
        query: Map<String, String>,
        authHeader: String?,
        body: String,
        remoteIp: String,
        userAgent: String,
    ): HttpReply {
        if (method == "GET" && path == "/healthz") {
            return HttpReply(200, JSONObject().put("status", "ok").put("service", "nookwatch").toString())
        }
        if (method == "POST" && path == "/api/v1/pairings/redeem") {
            return handleRedeem(body, remoteIp, userAgent)
        }

        val caller = when (val auth = authenticateHeader(authHeader, remoteIp, userAgent)) {
            is AuthResult.RateLimited -> return HttpReply(
                429,
                errorJson("rate_limited", "Too many attempts."),
                mapOf("Retry-After" to auth.retryAfterSeconds.toString()),
            )
            is AuthResult.Fail -> return errorReply(401, auth.code, auth.message)
            is AuthResult.Ok -> auth.viewer
        }

        return when {
            method == "GET" && path == "/api/v1/me" -> HttpReply(
                200,
                JSONObject()
                    .put("device", JSONObject().put("id", caller.id).put("role", "viewer").put("name", caller.name))
                    .put("room", JSONObject().put("id", roomId).put("name", roomName))
                    .toString(),
            )
            method == "GET" && path == "/api/v1/devices" -> handleDevices(caller.id)
            method == "DELETE" && path.startsWith("/api/v1/devices/") -> {
                val targetId = path.removePrefix("/api/v1/devices/")
                handleRevokeOne(caller.id, targetId, remoteIp, userAgent)
            }
            method == "POST" && path == "/api/v1/devices/revoke-all" -> {
                val actions = mutableListOf<Action>()
                val count = synchronized(lock) { revokeAllLocked(caller.id, remoteIp, userAgent, actions) }
                runActions(actions)
                HttpReply(200, JSONObject().put("revoked", count).toString())
            }
            method == "GET" && path == "/api/v1/audit" -> {
                val limit = (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
                val events = synchronized(lock) { persistence.recentAudit(limit) }
                val arr = JSONArray()
                events.forEach { e ->
                    arr.put(
                        JSONObject()
                            .put("id", e.id)
                            .put("at", e.at)
                            .put("device_id", e.deviceId)
                            .put("event", e.event)
                            .put("detail", e.detail),
                    )
                }
                HttpReply(200, JSONObject().put("events", arr).toString())
            }
            method == "GET" && path == "/api/v1/ice-config" -> {
                val servers = JSONArray()
                if (stunUrls.isNotEmpty()) {
                    val urls = JSONArray()
                    stunUrls.forEach { urls.put(it) }
                    servers.put(JSONObject().put("urls", urls))
                }
                HttpReply(
                    200,
                    JSONObject()
                        .put("ice_servers", servers)
                        .put("provider", "stun-only")
                        .put("ttl_seconds", 3600)
                        .toString(),
                )
            }
            else -> errorReply(404, "not_found", "Endpoint not found.")
        }
    }

    private fun handleRedeem(body: String, remoteIp: String, userAgent: String): HttpReply {
        val nowMs = clock()
        val now = iso(nowMs)
        synchronized(lock) {
            val blocked = redeemGlobalFailures.blockedRetryAfter("", nowMs)
                ?: redeemFailures.blockedRetryAfter(remoteIp, nowMs)
            if (blocked != null) {
                auditThrottledLocked(now, "", "rate_limited", "redeem", remoteIp, userAgent, nowMs)
                return HttpReply(
                    429,
                    errorJson("rate_limited", "Too many attempts."),
                    mapOf("Retry-After" to blocked.toString()),
                )
            }
        }

        val o = parseJsonObject(body) ?: return errorReply(400, "bad_request", "Invalid JSON body.")
        val keys = o.keys().asSequence().toSet()
        val hasCode = "code" in keys
        val hasQr = "pairing_id" in keys || "secret" in keys
        val allowed = if (hasCode) setOf("code", "device_name") else setOf("pairing_id", "secret", "device_name")
        if ((hasCode && hasQr) || (!hasCode && !hasQr) || !allowed.containsAll(keys)) {
            return errorReply(400, "bad_request", "Send a 6-digit code or pairing_id + secret, not both.")
        }

        val nameCheck = checkName(o.optString("device_name"), "Device name")
        if (nameCheck is NameCheck.Fail) return errorReply(400, "bad_name", "Invalid device name.")
        val deviceName = (nameCheck as NameCheck.Ok).name

        var devicesChanged = false
        val reply = synchronized(lock) {
            val blocked = redeemGlobalFailures.blockedRetryAfter("", nowMs)
                ?: redeemFailures.blockedRetryAfter(remoteIp, nowMs)
            if (blocked != null) {
                auditThrottledLocked(now, "", "rate_limited", "redeem", remoteIp, userAgent, nowMs)
                return@synchronized HttpReply(
                    429,
                    errorJson("rate_limited", "Too many attempts."),
                    mapOf("Retry-After" to blocked.toString()),
                )
            }

            val found: ActivePairing? = if (hasCode) {
                val code = o.optString("code").trim()
                pairings.values.lastOrNull { it.code == code }
            } else {
                val id = o.optString("pairing_id")
                pairings[id]
            }

            if (found == null) {
                recordRedeemFailureLocked(remoteIp, nowMs)
                auditLocked(now, "", "pair_failed", "unknown", remoteIp, userAgent)
                return@synchronized errorReply(400, "pairing_invalid", "Pairing code does not match.")
            }
            if (found.used) {
                recordRedeemFailureLocked(remoteIp, nowMs)
                auditLocked(now, "", "pair_failed", "used", remoteIp, userAgent)
                return@synchronized errorReply(410, "pairing_used", "Pairing code already used.")
            }
            if (nowMs >= found.expiresAtMs) {
                recordRedeemFailureLocked(remoteIp, nowMs)
                auditLocked(now, "", "pair_failed", "expired", remoteIp, userAgent)
                return@synchronized errorReply(410, "pairing_expired", "Pairing code expired.")
            }
            if (!hasCode) {
                val secret = o.optString("secret")
                if (secret.isEmpty() || !MessageDigest.isEqual(found.secretHash, sha256(secret))) {
                    found.wrongSecrets++
                    if (found.wrongSecrets >= 5) found.used = true
                    recordRedeemFailureLocked(remoteIp, nowMs)
                    auditLocked(now, "", "pair_failed", "bad_secret", remoteIp, userAgent)
                    return@synchronized errorReply(400, "pairing_invalid", "Pairing code does not match.")
                }
            }

            found.used = true
            val devId = "dev_" + hex(16)
            val secret = base64Url(32)
            val token = "nw1.$devId.$secret"
            val stored = LocalPersistence.StoredViewer(devId, roomId, deviceName, sha256(secret), now, now, null)
            viewers[devId] = stored
            persistence.insertViewer(stored)
            auditLocked(now, devId, "pair_created", deviceName, remoteIp, userAgent)
            devicesChanged = true
            HttpReply(
                201,
                JSONObject()
                    .put("device_id", devId)
                    .put("room_id", roomId)
                    .put("room_name", roomName)
                    .put("role", "viewer")
                    .put("token", token)
                    .toString(),
            )
        }
        if (devicesChanged) bridge.onDevicesChanged()
        return reply
    }

    private fun handleDevices(callerId: String): HttpReply = synchronized(lock) {
        val arr = JSONArray()
        arr.put(
            JSONObject()
                .put("id", cameraId)
                .put("role", "camera")
                .put("name", cameraName)
                .put("created_at", cameraCreatedAt)
                .put("last_seen_at", isoNow())
                .put("online", cameraOnline)
                .put("watching", watching.isNotEmpty())
                .put("you", false),
        )
        viewers.values.filter { it.revokedAt == null }.forEach { v ->
            arr.put(
                JSONObject()
                    .put("id", v.id)
                    .put("role", "viewer")
                    .put("name", v.name)
                    .put("created_at", v.createdAt)
                    .put("last_seen_at", v.lastSeenAt)
                    .put("online", viewerConn.containsKey(v.id))
                    .put("watching", watching.contains(v.id))
                    .put("you", v.id == callerId),
            )
        }
        HttpReply(200, JSONObject().put("devices", arr).put("limit", Protocol.MAX_VIEWERS).toString())
    }

    private fun handleRevokeOne(callerId: String, targetId: String, ip: String, ua: String): HttpReply {
        val actions = mutableListOf<Action>()
        val ok = synchronized(lock) { revokeOneLocked(callerId, targetId, ip, ua, actions) }
        runActions(actions)
        return if (ok) {
            HttpReply(200, JSONObject().put("revoked", 1).toString())
        } else {
            errorReply(404, "not_found", "Device not found.")
        }
    }

    // ---------- WebSocket lifecycle ----------

    /**
     * Checks per-IP WebSocket handshake and auth-failure budgets before
     * sending 101 Switching Protocols. Returns null if allowed, or Retry-After
     * seconds if the client must receive 429 Too Many Requests.
     */
    fun allowWsHandshake(remoteIp: String, userAgent: String): Long? = synchronized(lock) {
        val nowMs = clock()
        val blocked = authFailures.blockedRetryAfter(remoteIp, nowMs)
            ?: wsHandshakes.allow(remoteIp, nowMs)
        if (blocked != null) {
            auditThrottledLocked(iso(nowMs), "", "rate_limited", "websocket_handshake", remoteIp, userAgent, nowMs)
        }
        blocked
    }

    fun isWsAuthenticated(connId: String): Boolean = synchronized(lock) {
        connections[connId]?.viewerId != null
    }

    fun onWsOpen(connId: String, socket: ViewerSocket, remoteIp: String, userAgent: String) {
        synchronized(lock) {
            connections[connId] = Connection(connId, socket, remoteIp, userAgent)
        }
    }

    fun onWsText(connId: String, text: String) {
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            val conn = connections[connId] ?: return
            val o = parseJsonObject(text)
            if (o == null) {
                if (conn.viewerId == null) {
                    val nowMs = clock()
                    authFailures.fail(conn.ip, nowMs)
                    auditThrottledLocked(iso(nowMs), "", "auth_failed", "bad_json", conn.ip, conn.ua, nowMs)
                }
                actions += Action.Close(conn.socket, Protocol.CLOSE_PROTOCOL, "bad_json")
                return@synchronized
            }
            val type = o.optString("type")
            if (conn.viewerId == null) {
                handleWsAuthLocked(conn, type, o, actions)
                return@synchronized
            }
            val viewerId = conn.viewerId!!
            val viewer = viewers[viewerId]
            if (viewer == null || viewer.revokedAt != null) {
                actions += Action.Close(conn.socket, Protocol.CLOSE_REVOKED, "session_revoked")
                return@synchronized
            }
            handleWsMessageLocked(conn, viewer, type, o, actions)
        }
        runActions(actions)
    }

    fun onWsClose(connId: String) {
        val actions = mutableListOf<Action>()
        synchronized(lock) {
            val conn = connections.remove(connId) ?: return
            val vid = conn.viewerId ?: return
            if (viewerConn[vid]?.connId != connId) return
            viewerConn.remove(vid)
            val now = isoNow()
            auditLocked(now, vid, "viewer_disconnected", "", conn.ip, conn.ua)
            if (watching.remove(vid)) {
                val last = watching.isEmpty()
                auditLocked(now, vid, "watch_stopped", "viewer_disconnected", conn.ip, conn.ua)
                if (last) {
                    auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), conn.ip, conn.ua)
                    streamStartedAtMs = null
                }
                actions += Action.ToCamera(ServerMessage.StreamStop(vid, "viewer_disconnected", last))
            }
            broadcastStateLocked(actions)
            actions += Action.DevicesChanged
        }
        runActions(actions)
    }

    private fun handleWsAuthLocked(conn: Connection, type: String, o: JSONObject, actions: MutableList<Action>) {
        val nowMs = clock()
        if (authFailures.blockedRetryAfter(conn.ip, nowMs) != null) {
            auditThrottledLocked(iso(nowMs), "", "rate_limited", "ws_auth", conn.ip, conn.ua, nowMs)
            actions += Action.Close(conn.socket, Protocol.CLOSE_RATE_LIMITED, "rate_limited")
            return
        }
        val keys = o.keys().asSequence().toSet()
        if (type != "auth" || keys != setOf("type", "token")) {
            authFailures.fail(conn.ip, nowMs)
            auditThrottledLocked(iso(nowMs), "", "auth_failed", "auth_required", conn.ip, conn.ua, nowMs)
            actions += Action.Close(conn.socket, Protocol.CLOSE_PROTOCOL, "auth_required")
            return
        }
        val token = o.optString("token")
        when (val r = verifyTokenLocked(token, conn.ip, conn.ua, nowMs)) {
            is AuthResult.RateLimited -> {
                actions += Action.Close(conn.socket, Protocol.CLOSE_RATE_LIMITED, "rate_limited")
            }
            is AuthResult.Fail -> {
                val code = if (r.code == "session_revoked") Protocol.CLOSE_REVOKED else Protocol.CLOSE_UNAUTHORIZED
                actions += Action.Close(conn.socket, code, r.code)
            }
            is AuthResult.Ok -> {
                val v = r.viewer
                viewerConn[v.id]?.let { old ->
                    if (old.connId != conn.connId) {
                        actions += Action.Close(old.socket, Protocol.CLOSE_REPLACED, "replaced")
                    }
                }
                conn.viewerId = v.id
                viewerConn[v.id] = conn
                val now = iso(nowMs)
                viewers[v.id] = v.copy(lastSeenAt = now)
                persistence.touchViewer(v.id, now)
                auditLocked(now, v.id, "viewer_connected", v.name, conn.ip, conn.ua)
                actions += Action.Send(
                    conn.socket,
                    JSONObject()
                        .put("type", "auth_ok")
                        .put(
                            "device",
                            JSONObject()
                                .put("id", v.id)
                                .put("role", "viewer")
                                .put("name", v.name)
                                .put("room_id", roomId),
                        )
                        .toString(),
                )
                broadcastStateLocked(actions)
                actions += Action.DevicesChanged
            }
        }
    }

    private fun handleWsMessageLocked(
        conn: Connection,
        viewer: LocalPersistence.StoredViewer,
        type: String,
        o: JSONObject,
        actions: MutableList<Action>,
    ) {
        val keys = o.keys().asSequence().toSet()
        val now = isoNow()
        when (type) {
            "ping" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Unknown field.", actions)
                } else {
                    actions += Action.Send(conn.socket, JSONObject().put("type", "pong").toString())
                }
            }
            "watch_start" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Unknown field.", actions)
                    return
                }
                if (!cameraOnline) {
                    sendWsErrorLocked(conn.socket, "camera_offline", type, "Camera is offline.", actions)
                    return
                }
                if (viewer.id !in watching && watching.size >= Protocol.MAX_VIEWERS) {
                    auditLocked(now, viewer.id, "viewer_limit_reached", "limit=${Protocol.MAX_VIEWERS}", conn.ip, conn.ua)
                    sendWsErrorLocked(conn.socket, "viewer_limit_reached", type, "Limit of 2 simultaneous viewers reached.", actions)
                    return
                }
                val first = watching.isEmpty()
                watching.add(viewer.id)
                if (first) {
                    streamStartedAtMs = clock()
                    auditLocked(now, cameraId, "stream_started", viewer.id, conn.ip, conn.ua)
                }
                auditLocked(now, viewer.id, "watch_started", viewer.name, conn.ip, conn.ua)
                broadcastStateLocked(actions)
                actions += Action.ToCamera(ServerMessage.StreamStart(viewer.id, viewer.name, first))
                actions += Action.DevicesChanged
            }
            "watch_stop" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Unknown field.", actions)
                    return
                }
                if (watching.remove(viewer.id)) {
                    val last = watching.isEmpty()
                    auditLocked(now, viewer.id, "watch_stopped", "viewer_stopped", conn.ip, conn.ua)
                    if (last) {
                        auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), conn.ip, conn.ua)
                        streamStartedAtMs = null
                    }
                    broadcastStateLocked(actions)
                    actions += Action.ToCamera(ServerMessage.StreamStop(viewer.id, "viewer_stopped", last))
                    actions += Action.DevicesChanged
                }
            }
            "answer" -> {
                if (keys != setOf("type", "sdp")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Invalid answer format.", actions)
                    return
                }
                if (viewer.id !in watching) {
                    auditLocked(now, viewer.id, "message_rejected", "answer_not_watching", conn.ip, conn.ua)
                    sendWsErrorLocked(conn.socket, "forbidden", type, "Start watching before sending an answer.", actions)
                    return
                }
                val sdp = o.optString("sdp")
                if (!sdp.startsWith("v=0") || sdp.length > MAX_SDP_BYTES) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Invalid SDP.", actions)
                    return
                }
                actions += Action.ToCamera(ServerMessage.Answer(viewer.id, sdp))
            }
            "ice_candidate" -> {
                if (keys != setOf("type", "candidate")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Invalid ICE candidate format.", actions)
                    return
                }
                if (viewer.id !in watching) {
                    auditLocked(now, viewer.id, "message_rejected", "ice_not_watching", conn.ip, conn.ua)
                    sendWsErrorLocked(conn.socket, "forbidden", type, "Start watching before sending candidates.", actions)
                    return
                }
                val c = o.optJSONObject("candidate")
                if (c == null) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Empty candidate.", actions)
                    return
                }
                val mid = if (c.has("sdpMid") && !c.isNull("sdpMid")) c.optString("sdpMid") else null
                val idx = if (c.has("sdpMLineIndex") && !c.isNull("sdpMLineIndex")) c.optInt("sdpMLineIndex") else null
                actions += Action.ToCamera(ServerMessage.Ice(viewer.id, Candidate(c.optString("candidate"), mid, idx)))
            }
            "revoke" -> {
                if (keys != setOf("type", "device_id")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Invalid field.", actions)
                    return
                }
                val targetId = o.optString("device_id")
                if (!revokeOneLocked(viewer.id, targetId, conn.ip, conn.ua, actions)) {
                    sendWsErrorLocked(conn.socket, "not_found", type, "Device not found.", actions)
                }
            }
            "camera_switch" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_message", type, "Unknown field.", actions)
                    return
                }
                if (!cameraOnline) {
                    sendWsErrorLocked(conn.socket, "camera_offline", type, "Camera is offline.", actions)
                    return
                }
                if (viewer.id !in watching) {
                    sendWsErrorLocked(conn.socket, "not_watching", type, "Start watching first.", actions)
                    return
                }
                auditLocked(now, viewer.id, "camera_switch", viewer.name, conn.ip, conn.ua)
                actions += Action.ToCamera(ServerMessage.CameraSwitch(viewer.id))
            }
            "revoke_all" -> {
                if (keys != setOf("type")) {
                    sendWsErrorLocked(conn.socket, "bad_request", type, "Invalid field.", actions)
                    return
                }
                revokeAllLocked(viewer.id, conn.ip, conn.ua, actions)
            }
            else -> {
                auditLocked(now, viewer.id, "message_rejected", type, conn.ip, conn.ua)
                sendWsErrorLocked(conn.socket, "forbidden", type, "Message not allowed.", actions)
            }
        }
    }

    // ---------- Internal helpers ----------

    private sealed interface AuthResult {
        data class Ok(val viewer: LocalPersistence.StoredViewer) : AuthResult
        data class Fail(val code: String, val message: String) : AuthResult
        data class RateLimited(val retryAfterSeconds: Long) : AuthResult
    }

    private fun authenticateHeader(authHeader: String?, ip: String, ua: String): AuthResult = synchronized(lock) {
        val nowMs = clock()
        authFailures.blockedRetryAfter(ip, nowMs)?.let { wait ->
            auditThrottledLocked(iso(nowMs), "", "rate_limited", "rest_auth", ip, ua, nowMs)
            return@synchronized AuthResult.RateLimited(wait)
        }
        if (authHeader == null || !authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authFailures.fail(ip, nowMs)
            auditThrottledLocked(iso(nowMs), "", "auth_failed", "missing_bearer", ip, ua, nowMs)
            return@synchronized AuthResult.Fail("unauthorized", "Token required.")
        }
        verifyTokenLocked(authHeader.substring(7).trim(), ip, ua, nowMs)
    }

    private fun verifyTokenLocked(token: String, ip: String, ua: String, nowMs: Long): AuthResult {
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != "nw1" || !parts[1].startsWith("dev_") || parts[2].length < 32) {
            authFailures.fail(ip, nowMs)
            auditThrottledLocked(iso(nowMs), "", "auth_failed", "malformed", ip, ua, nowMs)
            return AuthResult.Fail("unauthorized", "Invalid token.")
        }
        val viewer = viewers[parts[1]]
        if (viewer == null || viewer.roomId != roomId) {
            authFailures.fail(ip, nowMs)
            auditThrottledLocked(iso(nowMs), "", "auth_failed", "unknown", ip, ua, nowMs)
            return AuthResult.Fail("unauthorized", "Unknown token.")
        }
        if (!MessageDigest.isEqual(viewer.tokenHash, sha256(parts[2]))) {
            authFailures.fail(ip, nowMs)
            auditThrottledLocked(iso(nowMs), viewer.id, "auth_failed", "mismatch", ip, ua, nowMs)
            return AuthResult.Fail("unauthorized", "Invalid token.")
        }
        if (viewer.revokedAt != null) {
            authFailures.fail(ip, nowMs)
            auditThrottledLocked(iso(nowMs), viewer.id, "auth_failed", "revoked", ip, ua, nowMs)
            return AuthResult.Fail("session_revoked", "This device session has been revoked.")
        }
        return AuthResult.Ok(viewer)
    }

    private fun revokeOneLocked(
        byId: String,
        targetId: String,
        ip: String,
        ua: String,
        actions: MutableList<Action>,
    ): Boolean {
        val target = viewers[targetId] ?: return false
        if (target.revokedAt != null) return false
        val now = isoNow()
        viewers[targetId] = target.copy(revokedAt = now)
        persistence.revokeViewer(roomId, targetId, now)
        auditLocked(now, targetId, "session_revoked", "by=$byId", ip, ua)
        viewerConn.remove(targetId)?.let { c ->
            actions += Action.Send(c.socket, JSONObject().put("type", "session_revoked").put("by", byId).toString())
            actions += Action.Close(c.socket, Protocol.CLOSE_REVOKED, "session_revoked")
        }
        if (watching.remove(targetId)) {
            val last = watching.isEmpty()
            auditLocked(now, targetId, "watch_stopped", Protocol.REASON_REVOKED, ip, ua)
            if (last) {
                auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), ip, ua)
                streamStartedAtMs = null
            }
            actions += Action.ToCamera(ServerMessage.StreamStop(targetId, Protocol.REASON_REVOKED, last))
        }
        broadcastStateLocked(actions)
        actions += Action.DevicesChanged
        return true
    }

    private fun revokeAllLocked(byId: String, ip: String, ua: String, actions: MutableList<Action>): Int {
        val now = isoNow()
        val count = persistence.revokeAllViewers(roomId, now)
        val activeIds = viewers.values.filter { it.revokedAt == null }.map { it.id }
        activeIds.forEach { id ->
            viewers[id]?.let { viewers[id] = it.copy(revokedAt = now) }
            auditLocked(now, id, "session_revoked", "by=$byId", ip, ua)
            viewerConn.remove(id)?.let { c ->
                actions += Action.Send(c.socket, JSONObject().put("type", "session_revoked").put("by", byId).toString())
                actions += Action.Close(c.socket, Protocol.CLOSE_REVOKED, "session_revoked")
            }
        }
        if (watching.isNotEmpty()) {
            val list = watching.toList()
            watching.clear()
            list.forEachIndexed { idx, vid ->
                auditLocked(now, vid, "watch_stopped", Protocol.REASON_REVOKED, ip, ua)
                actions += Action.ToCamera(ServerMessage.StreamStop(vid, Protocol.REASON_REVOKED, idx == list.lastIndex))
            }
            auditLocked(now, cameraId, "stream_stopped", streamDetailLocked(), ip, ua)
            streamStartedAtMs = null
        }
        actions += Action.DevicesChanged
        return maxOf(count, activeIds.size)
    }

    private fun broadcastStateLocked(actions: MutableList<Action>) {
        val onlineCount = viewerConn.size
        val watchCount = watching.size
        for ((vid, conn) in viewerConn) {
            val state = JSONObject()
                .put("camera_online", cameraOnline)
                .put("watching", watchCount)
                .put("limit", Protocol.MAX_VIEWERS)
                .put("viewers_online", onlineCount)
                .put("you_watching", watching.contains(vid))
            cameraFacing?.let { state.put("camera_facing", it) }
            actions += Action.Send(conn.socket, JSONObject().put("type", "state").put("state", state).toString())
        }
    }

    private fun sendWsErrorLocked(
        socket: ViewerSocket,
        code: String,
        requestType: String,
        message: String,
        actions: MutableList<Action>,
    ) {
        actions += Action.Send(
            socket,
            JSONObject()
                .put("type", "error")
                .put("code", code)
                .put("request_type", requestType)
                .put("message", message)
                .toString(),
        )
    }

    private fun recordRedeemFailureLocked(ip: String, nowMs: Long) {
        redeemFailures.fail(ip, nowMs)
        redeemGlobalFailures.fail("", nowMs)
    }

    /** Caps append-only SQLite audit writes for noisy events (rate_limited/auth_failed) to 1 per IP per minute. */
    private fun auditThrottledLocked(
        at: String,
        deviceId: String,
        event: String,
        detail: String,
        ip: String,
        ua: String,
        nowMs: Long,
    ) {
        if (auditThrottle.allow("$event:$ip", nowMs) == null) {
            auditLocked(at, deviceId, event, detail, ip, ua)
        }
    }

    private fun auditLocked(at: String, deviceId: String, event: String, detail: String, ip: String, ua: String) {
        persistence.appendAudit(at, deviceId, event, detail.take(120), ip.take(64), ua.take(120))
    }

    private fun streamDetailLocked(): String {
        val start = streamStartedAtMs ?: return ""
        val secs = ((clock() - start) / 1000L).coerceAtLeast(0)
        return "duration=${secs}s"
    }

    private fun runActions(actions: List<Action>) {
        for (a in actions) {
            when (a) {
                is Action.Send -> runCatching { a.socket.sendText(a.text) }
                is Action.Close -> runCatching { a.socket.close(a.code, a.reason) }
                is Action.ToCamera -> bridge.onCameraMessage(a.message)
                Action.DevicesChanged -> bridge.onDevicesChanged()
            }
        }
    }

    private fun parseJsonObject(text: String): JSONObject? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun nextUniqueCode(): String {
        val used = synchronized(lock) { pairings.values.filter { !it.used }.map { it.code }.toSet() }
        repeat(32) {
            val c = "%06d".format(random.nextInt(1_000_000))
            if (c !in used) return c
        }
        return "%06d".format(random.nextInt(1_000_000))
    }

    private fun hex(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun base64Url(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))

    private fun isoNow(): String = iso(clock())

    companion object {
        private const val REDEEM_MAX_FAILS = 5
        private const val REDEEM_GLOBAL_MAX_FAILS = 100
        private const val AUTH_MAX_FAILS = 10
        private const val WS_HANDSHAKES_PER_MIN = 30
        private const val RATE_WINDOW_MS = 5 * 60 * 1000L
        private const val AUDIT_THROTTLE_WINDOW_MS = 60 * 1000L
        private const val SWEEP_COOLDOWN_MS = 10 * 1000L
        private const val SWEEP_AT = 64
        internal const val MAX_RATE_KEYS = 256
        internal const val MAX_SDP_BYTES = 32 * 1024

        private val ISO_FMT = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

        fun iso(ms: Long): String = ISO_FMT.format(Instant.ofEpochMilli(ms))

        fun newId(prefix: String, random: SecureRandom = SecureRandom()): String {
            val b = ByteArray(16)
            random.nextBytes(b)
            return prefix + b.joinToString("") { "%02x".format(it) }
        }

        private fun errorJson(code: String, message: String): String =
            JSONObject().put("error", JSONObject().put("code", code).put("message", message)).toString()

        private fun errorReply(status: Int, code: String, message: String): HttpReply =
            HttpReply(status, errorJson(code, message))
    }
}
